package io.github.sweetzonzi.voxel_carve.core;

import io.github.sweetzonzi.voxel_carve.VoxelCarve;
import io.github.sweetzonzi.voxel_carve.api.VoxelSpace;
import io.github.sweetzonzi.voxel_carve.api.VoxelSpaceProvider;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@link VoxelSpaceProvider} 的线程安全注册表与异常/返回值隔离分派器。
 * <p>
 * 外部空间提供者可能运行在 {@code ServerLevel#onBlockStateChange}、{@code LevelTickEvent.Post} 与客户端渲染热路径上，
 * 本类负责空表 O(1) 短路、按注册顺序首个命中分派、异常捕获（限频告警）、四元数归一化及 {@code null}/非有限数/非法缩放降级保护。
 */
public final class VoxelSpaceRegistry {

    /** 允许的最小正缩放系数（防止极小缩放导致反投影局部相机坐标溢出 {@code int} 范围）。 */
    public static final double MIN_RENDER_SCALE = 1.0e-3;
    /** 允许的最大正缩放系数。 */
    public static final double MAX_RENDER_SCALE = 1.0e4;

    private static final long ERROR_LOG_INTERVAL_MS = 5_000L;
    private static final CopyOnWriteArrayList<VoxelSpaceProvider> PROVIDERS = new CopyOnWriteArrayList<>();
    private static final AtomicLong LAST_ERROR_LOG_MS = new AtomicLong(0L);

    /**
     * 解析结果二元组：同时携带命中的提供者与变换句柄，用于客户端按 {@code (provider, spaceKey)} 隔离分槽。
     *
     * @param provider  命中该区块的提供者
     * @param transform 对应的区块空间变换句柄
     */
    public record ResolvedSpace(
        @NotNull VoxelSpaceProvider provider,
        @NotNull VoxelSpaceProvider.ChunkTransform transform
    ) {}

    private VoxelSpaceRegistry() {
    }

    /**
     * 解析存储区块所属的逻辑空间（服务端主线程）。
     * @param level 所在维度
     * @param chunkX 存储区块 X
     * @param chunkZ 存储区块 Z
     * @return 活动空间快照，普通区块或查询失败时为空
     */
    public static @Nullable VoxelSpace snapshot(ServerLevel level, int chunkX, int chunkZ) {
        ResolvedSpace owner = resolveChunkWithProvider(level, chunkX, chunkZ);
        if (owner == null) return null;
        Object key = getSpaceKeySafe(owner.transform());
        if (key == null) return null;
        try {
            return owner.provider().snapshot(level, key);
        } catch (RuntimeException | LinkageError e) {
            logErrorRateLimited("snapshot", owner.provider(), e);
            return null;
        }
    }

    /**
     * 收集相交空间并隔离平台查询异常（服务端主线程）。
     * @param level 所在维度
     * @param bounds 世界包围盒，单位格
     * @return 查询成功的空间快照列表
     */
    public static List<VoxelSpace> intersecting(ServerLevel level, AABB bounds) {
        if (PROVIDERS.isEmpty()) return List.of();
        List<VoxelSpace> spaces = new ArrayList<>();
        for (VoxelSpaceProvider provider : PROVIDERS) {
            try {
                provider.collectIntersecting(level, bounds, spaces::add);
            } catch (RuntimeException | LinkageError e) {
                logErrorRateLimited("collectIntersecting", provider, e);
            }
        }
        return spaces;
    }

    /**
     * 注册空间映射提供者（幂等去重，任意线程安全）。
     *
     * @param provider 空间映射提供者（不可为 {@code null}）
     */
    public static void register(@NotNull VoxelSpaceProvider provider) {
        PROVIDERS.addIfAbsent(Objects.requireNonNull(provider, "provider"));
    }

    /**
     * 注销已注册的空间映射提供者（任意线程安全）。
     *
     * @param provider 待注销的空间映射提供者（不可为 {@code null}）
     */
    public static void unregister(@NotNull VoxelSpaceProvider provider) {
        PROVIDERS.remove(Objects.requireNonNull(provider, "provider"));
    }

    /**
     * 返回当前是否已注册任意空间映射提供者（任意线程安全）。
     *
     * @return 存在至少一个提供者时返回 {@code true}
     */
    public static boolean hasProviders() {
        return !PROVIDERS.isEmpty();
    }

    /**
     * 判断指定提供者当前是否仍处于已注册状态（任意线程安全）。
     *
     * @param provider 待查询的提供者
     * @return 仍已注册时返回 {@code true}
     */
    public static boolean isRegistered(@NotNull VoxelSpaceProvider provider) {
        return PROVIDERS.contains(provider);
    }

    /**
     * 按注册顺序解析指定区块的空间变换句柄，单提供者抛异常时自动隔离并继续尝试后续提供者。
     *
     * @param level  所属世界
     * @param chunkX 区块 X 坐标
     * @param chunkZ 区块 Z 坐标
     * @return 首个非 {@code null} 的变换句柄；无提供者命中时返回 {@code null}
     */
    public static @Nullable VoxelSpaceProvider.ChunkTransform resolveChunk(
        @NotNull Level level,
        int chunkX,
        int chunkZ
    ) {
        if (PROVIDERS.isEmpty()) return null;
        for (VoxelSpaceProvider provider : PROVIDERS) {
            try {
                VoxelSpaceProvider.ChunkTransform transform = provider.resolveChunk(level, chunkX, chunkZ);
                if (transform != null) {
                    return transform;
                }
            } catch (RuntimeException | LinkageError e) {
                logErrorRateLimited("resolveChunk", provider, e);
            }
        }
        return null;
    }

    /**
     * 按注册顺序解析指定区块的空间变换句柄及其归属提供者，用于客户端按 {@code (provider, spaceKey)} 隔离分槽。
     *
     * @param level  所属世界
     * @param chunkX 区块 X 坐标
     * @param chunkZ 区块 Z 坐标
     * @return 首个非 {@code null} 命中的提供者与变换句柄；无提供者命中时返回 {@code null}
     */
    public static @Nullable ResolvedSpace resolveChunkWithProvider(
        @NotNull Level level,
        int chunkX,
        int chunkZ
    ) {
        if (PROVIDERS.isEmpty()) return null;
        for (VoxelSpaceProvider provider : PROVIDERS) {
            try {
                VoxelSpaceProvider.ChunkTransform transform = provider.resolveChunk(level, chunkX, chunkZ);
                if (transform != null) {
                    return new ResolvedSpace(provider, transform);
                }
            } catch (RuntimeException | LinkageError e) {
                logErrorRateLimited("resolveChunk", provider, e);
            }
        }
        return null;
    }

    /**
     * 按注册顺序查询指定区块的自定义追踪玩家集合，单提供者抛异常时自动隔离并继续尝试后续提供者。
     *
     * @param level    服务端世界
     * @param chunkPos 目标区块坐标
     * @return 首个非 {@code null} 的玩家集合；无提供者接管时返回 {@code null}
     */
    public static @Nullable Collection<ServerPlayer> getTrackingPlayers(
        @NotNull ServerLevel level,
        @NotNull ChunkPos chunkPos
    ) {
        if (PROVIDERS.isEmpty()) return null;
        for (VoxelSpaceProvider provider : PROVIDERS) {
            try {
                Collection<ServerPlayer> players = provider.getTrackingPlayers(level, chunkPos);
                if (players != null) {
                    return players;
                }
            } catch (RuntimeException | LinkageError e) {
                logErrorRateLimited("getTrackingPlayers", provider, e);
            }
        }
        return null;
    }

    /**
     * 带异常隔离读取变换句柄所属子空间身份键。
     *
     * @param transform 变换句柄
     * @return 稳定子空间身份键，或 {@code null}（未启用移动红热或异常降级）
     */
    public static @Nullable Object getSpaceKeySafe(@NotNull VoxelSpaceProvider.ChunkTransform transform) {
        if (transform == VoxelSpaceProvider.ChunkTransform.IDENTITY) {
            return null;
        }
        try {
            return transform.spaceKey();
        } catch (RuntimeException | LinkageError e) {
            logErrorRateLimited("spaceKey", transform, e);
            return null;
        }
    }

    /**
     * 带前置复位、异常隔离、有限数/缩放区间护栏与四元数原地归一化的安全渲染位姿查询（零每帧堆分配）。
     *
     * @param provider    归属空间提供者（若已注销直接返回 {@code false}）
     * @param transform   目标子空间的变换句柄
     * @param level       当前活跃客户端世界
     * @param partialTick 当前帧部分刻
     * @param out         调用方复用的位姿输出载体
     * @return 成功填充并校验通过时返回 {@code true}；否则返回 {@code false}
     */
    public static boolean fillRenderPoseSafe(
        @NotNull VoxelSpaceProvider provider,
        @NotNull VoxelSpaceProvider.ChunkTransform transform,
        @NotNull Level level,
        float partialTick,
        @NotNull VoxelSpaceProvider.RenderPose out
    ) {
        if (!PROVIDERS.contains(provider) || transform == VoxelSpaceProvider.ChunkTransform.IDENTITY) {
            return false;
        }
        out.reset();
        try {
            if (!transform.fillRenderPose(level, partialTick, out)) {
                return false;
            }
        } catch (RuntimeException | LinkageError e) {
            logErrorRateLimited("fillRenderPose", transform, e);
            return false;
        }
        if (!validateAndNormalizePose(out)) {
            logInvalidValueRateLimited("fillRenderPose", transform, "non-finite/degenerate pose");
            return false;
        }
        return true;
    }

    /**
     * 校验 {@link VoxelSpaceProvider.RenderPose} 全字段有限、缩放位于合法区间、四元数非零，并在必要时原地归一化四元数。
     *
     * @param pose 待校验与归一化的位姿对象
     * @return 合法时返回 {@code true}；否则返回 {@code false}
     */
    public static boolean validateAndNormalizePose(@NotNull VoxelSpaceProvider.RenderPose pose) {
        if (!Double.isFinite(pose.localPivotX) || !Double.isFinite(pose.localPivotY) || !Double.isFinite(pose.localPivotZ)
            || !Double.isFinite(pose.worldPosX) || !Double.isFinite(pose.worldPosY) || !Double.isFinite(pose.worldPosZ)
            || !Double.isFinite(pose.rotX) || !Double.isFinite(pose.rotY)
            || !Double.isFinite(pose.rotZ) || !Double.isFinite(pose.rotW)
            || !Double.isFinite(pose.scaleX) || !Double.isFinite(pose.scaleY) || !Double.isFinite(pose.scaleZ)) {
            return false;
        }
        if (pose.scaleX < MIN_RENDER_SCALE || pose.scaleX > MAX_RENDER_SCALE
            || pose.scaleY < MIN_RENDER_SCALE || pose.scaleY > MAX_RENDER_SCALE
            || pose.scaleZ < MIN_RENDER_SCALE || pose.scaleZ > MAX_RENDER_SCALE) {
            return false;
        }
        double qLenSq = pose.rotX * pose.rotX + pose.rotY * pose.rotY + pose.rotZ * pose.rotZ + pose.rotW * pose.rotW;
        if (!Double.isFinite(qLenSq) || qLenSq <= 1.0e-12) {
            return false;
        }
        if (Math.abs(qLenSq - 1.0) > 1.0e-9) {
            double invLen = 1.0 / Math.sqrt(qLenSq);
            pose.rotX *= invLen;
            pose.rotY *= invLen;
            pose.rotZ *= invLen;
            pose.rotW *= invLen;
        }
        return true;
    }

    /**
     * 带异常、{@code null} 与有限数校验的安全点变换；失败时限频告警并退回原坐标点。
     *
     * @param transform  变换句柄
     * @param localPoint 存储空间坐标点
     * @return 合法的世界空间坐标点，失败时返回 {@code localPoint}
     */
    public static @NotNull Vec3 toWorldSafe(
        @NotNull VoxelSpaceProvider.ChunkTransform transform,
        @NotNull Vec3 localPoint
    ) {
        if (transform == VoxelSpaceProvider.ChunkTransform.IDENTITY) {
            return localPoint;
        }
        try {
            Vec3 mapped = transform.toWorld(localPoint);
            if (mapped != null
                && Double.isFinite(mapped.x)
                && Double.isFinite(mapped.y)
                && Double.isFinite(mapped.z)) {
                return mapped;
            }
            logInvalidValueRateLimited("toWorld", transform, mapped);
        } catch (RuntimeException | LinkageError e) {
            logErrorRateLimited("toWorld", transform, e);
        }
        return localPoint;
    }

    /**
     * 带异常、{@code null} 与有限数校验的安全包围盒变换；失败时限频告警并退回原包围盒。
     *
     * @param transform 变换句柄
     * @param localBox  存储空间轴对齐包围盒
     * @return 合法的世界空间外包盒，失败时返回 {@code localBox}
     */
    public static @NotNull AABB toWorldBoundsSafe(
        @NotNull VoxelSpaceProvider.ChunkTransform transform,
        @NotNull AABB localBox
    ) {
        if (transform == VoxelSpaceProvider.ChunkTransform.IDENTITY) {
            return localBox;
        }
        try {
            AABB mapped = transform.toWorldBounds(localBox);
            if (mapped != null
                && Double.isFinite(mapped.minX) && Double.isFinite(mapped.minY) && Double.isFinite(mapped.minZ)
                && Double.isFinite(mapped.maxX) && Double.isFinite(mapped.maxY) && Double.isFinite(mapped.maxZ)
                && mapped.minX <= mapped.maxX && mapped.minY <= mapped.maxY && mapped.minZ <= mapped.maxZ) {
                return mapped;
            }
            logInvalidValueRateLimited("toWorldBounds", transform, mapped);
        } catch (RuntimeException | LinkageError e) {
            logErrorRateLimited("toWorldBounds", transform, e);
        }
        return localBox;
    }

    private static void logErrorRateLimited(String operation, Object source, Throwable error) {
        if (shouldLogNow()) {
            VoxelCarve.LOGGER.warn(
                "VoxelSpaceProvider {} threw an exception in {}; falling back safely",
                source.getClass().getName(), operation, error
            );
        }
    }

    private static void logInvalidValueRateLimited(String operation, Object source, @Nullable Object value) {
        if (shouldLogNow()) {
            VoxelCarve.LOGGER.warn(
                "VoxelSpaceProvider {} returned invalid result ({}) from {}; falling back safely",
                source.getClass().getName(), value, operation
            );
        }
    }

    private static boolean shouldLogNow() {
        long now = System.currentTimeMillis();
        long prev = LAST_ERROR_LOG_MS.get();
        return (now - prev) >= ERROR_LOG_INTERVAL_MS && LAST_ERROR_LOG_MS.compareAndSet(prev, now);
    }
}
