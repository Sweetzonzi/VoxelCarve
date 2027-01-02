package io.github.sweetzonzi.voxel_carve.api;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.function.Consumer;

/**
 * 区块级非恒等空间映射提供者接口，通过 {@link TerrainVoxelDamage#registerSpaceProvider(VoxelSpaceProvider)} 注册。
 * <p>
 * 面向将区块存储在世界远端坐标、但渲染与物理空间经刚体/缩放变换映射到玩家所在世界空间的子空间或移动结构。
 * 默认不注册任何提供者，所有区块均视为普通固定地形（零查表开销）。多个模组可同时注册各自的提供者，
 * 查询时按注册顺序返回首个命中非 {@code null} 变换句柄的结果。
 * <p>
 * <b>内置可选兼容说明：</b>VoxelCarve 在当前版本已内置对主流区块式子空间模组（如 1.21.1 的 Sable、1.20.1 的 VS2）
 * 的可选兼容并在运行期自动注册，下游模组无需重复注册同类适配器；其他自定义子空间仍可通过本接口接入。
 * <p>
 * 注册后，VoxelCarve 会对命中的非恒等空间区块自动完成以下适配：
 * <ul>
 *     <li>服务端可雕刻性校验将方块中心映射至世界空间后再判定 {@code WorldBorder}；</li>
 *     <li>服务端渐进恢复防卡实体检测将方块包围盒映射为世界空间外包盒（匹配任意重叠的存活非旁观实体）；</li>
 *     <li>客户端微体素碎屑粒子、破坏音效与高温余烟坐标映射回世界空间；</li>
 *     <li>当 {@link ChunkTransform#spaceKey()} 非空且 {@link ChunkTransform#fillRenderPose} 返回当帧渲染位姿时，
 *         客户端延迟红热着色器（含原版/Sodium/Iris）与传统叠画红热均支持随移动子空间实时渲染；
 *         未提供渲染位姿时自动跳过红热渲染以安全降级；</li>
 *     <li>可选地通过 {@link #getTrackingPlayers} 覆盖实时雕刻/恢复增量包的接收玩家集合。</li>
 * </ul>
 * <p>
 * <b>空间与渲染约定：</b>
 * <ul>
 *     <li>若多个独立子空间共存于同一维度的存储坐标系中，不同子空间的实心方块之间应至少保留 {@code 1} 格空气缓冲，
 *         避免跨方块邻域剪枝、表面焦痕、穿孔投影红热、恢复生长与网格面剔除误跨到相邻子空间；</li>
 *     <li>客户端区块网格重烘焙依赖原版 {@code LevelRenderer#setSectionDirty} 能被宿主子空间渲染管线正确转发；</li>
 *     <li>延迟红热着色器依赖子空间不透明几何在 {@code AFTER_CUTOUT_BLOCKS} 阶段之前写入主深度缓冲
 *         （若极少数特殊子空间如单块特化渲染晚于该阶段，延迟红热将无法捕获其深度）。</li>
 * </ul>
 * <p>
 * <b>线程安全契约：</b>
 * <ul>
 *     <li>{@link #resolveChunk} 及返回的 {@link ChunkTransform} 仅在对应 {@link Level} 所属的主线程/渲染线程调用；</li>
 *     <li>{@link #getTrackingPlayers} 仅在服务端主线程调用。</li>
 * </ul>
 */
public interface VoxelSpaceProvider {

    /**
     * 解析指定区块是否属于本提供者管理的非恒等空间存储区。
     * <p>
     * 调用方会在整 Section 或整批方块处理前按区块调用一次并复用返回的 {@link ChunkTransform} 句柄。
     * 若区块属于存储区但当前不存在活跃的宿主世界变换（例如孤儿存储区块），应返回 {@link ChunkTransform#IDENTITY}，
     * 以明确区分于返回 {@code null} 的普通固定地形。
     *
     * @param level  所属世界（不可为 {@code null}）
     * @param chunkX 区块 X 坐标
     * @param chunkZ 区块 Z 坐标
     * @return 属于本提供者管理的非恒等空间时返回变换句柄；普通地形或不归本提供者管辖时返回 {@code null}
     */
    @Nullable ChunkTransform resolveChunk(@NotNull Level level, int chunkX, int chunkZ);

    /**
     * 获取指定空间的逻辑位姿（服务端主线程）。
     * @param level 所在维度
     * @param key 区块变换给出的空间标识
     * @return 活动空间快照，缺失或未支持查询时为空
     */
    default @Nullable VoxelSpace snapshot(ServerLevel level, Object key) {
        return null;
    }

    /**
     * 枚举与世界包围盒相交的活动空间（服务端主线程）。
     * @param level 所在维度
     * @param bounds 世界包围盒，单位格
     * @param result 每个空间调用一次的接收器
     */
    default void collectIntersecting(ServerLevel level, AABB bounds, Consumer<VoxelSpace> result) {
    }

    /**
     * 可选钩子：为指定区块提供需要接收实时微体素操作/兜底同步包的玩家集合。
     * <p>
     * 默认返回 {@code null}，表示沿用原版区块追踪分发（{@code PacketDistributor.sendToPlayersTrackingChunk}）。
     * 若子空间模组未重定向 {@code ChunkMap#getPlayers}，可覆写本方法返回当前追踪该区块的玩家集合
     * （返回空集合表示当前无人追踪，不会回退到原版分发）。
     * <p>
     * <b>调用线程：</b>仅限服务端主线程。
     *
     * @param level    服务端世界（不可为 {@code null}）
     * @param chunkPos 目标区块坐标（不可为 {@code null}）
     * @return 自定义接收玩家集合，或 {@code null} 表示交由后续提供者 / 原版追踪机制处理
     */
    default @Nullable Collection<ServerPlayer> getTrackingPlayers(
        @NotNull ServerLevel level,
        @NotNull ChunkPos chunkPos
    ) {
        return null;
    }

    /**
     * 单个非恒等空间区块到世界空间的坐标变换句柄。
     * <p>
     * 该句柄为函数式接口，只需实现 {@link #toWorld(Vec3)} 即可自动获得按 8 个角点精确计算旋转外包盒的
     * {@link #toWorldBounds(AABB)} 默认实现；对性能敏感的实现也可覆写 {@link #toWorldBounds(AABB)}。
     * 若希望该子空间同时支持客户端移动红热渲染，可额外部署 {@link #spaceKey()} 与 {@link #fillRenderPose}。
     */
    @FunctionalInterface
    interface ChunkTransform {

        /**
         * 恒等变换哨兵常量：用于标识区块属于非固定地形存储区（例如无活跃宿主的孤儿存储区块），
         * 但不改变坐标值且不参与红热渲染。与 {@link VoxelSpaceProvider#resolveChunk} 返回 {@code null}（普通地形）区分。
         */
        ChunkTransform IDENTITY = new ChunkTransform() {
            @Override
            public @NotNull Vec3 toWorld(@NotNull Vec3 localPoint) {
                return localPoint;
            }

            @Override
            public @NotNull AABB toWorldBounds(@NotNull AABB localBox) {
                return localBox;
            }
        };

        /**
         * 将存储空间坐标点映射到世界空间坐标点。
         *
         * @param localPoint 存储空间坐标点（单位：格，不可为 {@code null}）
         * @return 世界空间坐标点（单位：格，所有分量必须为有限实数）
         */
        @NotNull Vec3 toWorld(@NotNull Vec3 localPoint);

        /**
         * 将存储空间中的轴对齐包围盒变换为包含其 8 个顶点的世界空间外包盒。
         * <p>
         * 默认实现对 8 个角点逐一调用 {@link #toWorld(Vec3)} 并取分量最小/最大值构造 {@link AABB}，
         * 天然支持任意平移、旋转与缩放变换。
         *
         * @param localBox 存储空间轴对齐包围盒（单位：格，不可为 {@code null}）
         * @return 包含全部 8 个变换后顶点的世界空间外包盒（单位：格）
         */
        default @NotNull AABB toWorldBounds(@NotNull AABB localBox) {
            double minX = Double.POSITIVE_INFINITY;
            double minY = Double.POSITIVE_INFINITY;
            double minZ = Double.POSITIVE_INFINITY;
            double maxX = Double.NEGATIVE_INFINITY;
            double maxY = Double.NEGATIVE_INFINITY;
            double maxZ = Double.NEGATIVE_INFINITY;
            for (int mask = 0; mask < 8; mask++) {
                double x = (mask & 1) == 0 ? localBox.minX : localBox.maxX;
                double y = (mask & 2) == 0 ? localBox.minY : localBox.maxY;
                double z = (mask & 4) == 0 ? localBox.minZ : localBox.maxZ;
                Vec3 p = toWorld(new Vec3(x, y, z));
                if (p.x < minX) minX = p.x;
                if (p.y < minY) minY = p.y;
                if (p.z < minZ) minZ = p.z;
                if (p.x > maxX) maxX = p.x;
                if (p.y > maxY) maxY = p.y;
                if (p.z > maxZ) maxZ = p.z;
            }
            return new AABB(minX, minY, minZ, maxX, maxY, maxZ);
        }

        /**
         * 可选钩子：返回该区块所属子空间在同一提供者内唯一的稳定身份键（例如 {@code UUID} 或 {@code Long} 船体 ID）。
         * <p>
         * 同一刚体子空间的所有区块必须返回彼此 {@link Object#equals} 且 {@link Object#hashCode} 相等的键，
         * 以便客户端渲染器将同船所有红热方块合并为单次绘制 Pass。
         * VoxelCarve 内部按 {@code (VoxelSpaceProvider, spaceKey)} 二元组隔离分槽，不同提供者间不会发生键冲突。
         * <p>
         * 默认返回 {@code null}，表示该子空间不启用客户端红热渲染（安全降级）。
         *
         * @return 非空的稳定子空间身份键，或 {@code null} 表示跳过该子空间红热
         */
        default @Nullable Object spaceKey() {
            return null;
        }

        /**
         * 可选钩子：将本子空间当前渲染帧的插值局部→世界位姿写入调用方复用的 {@code out}（零堆分配）。
         * <p>
         * <b>实现契约：</b>
         * <ul>
         *     <li>本方法在存在活跃红热期间会跨多帧重复调用，实现方必须查询子空间的<b>实时当前渲染帧位姿</b>，
         *         切勿返回 {@link VoxelSpaceProvider#resolveChunk} 时刻捕获的静态快照；</li>
         *     <li>建议内部仅持有轻量身份标识（如 {@code UUID} / {@code long}），切勿强引用可卸载的客户端子世界对象，
         *         若子空间已离场、卸载或不属于 {@code level}，直接返回 {@code false}；</li>
         *     <li>若宿主子空间渲染器自身维护当帧已缓存的插值渲染位姿（例如 Sable 的无参 {@code renderPose()}
         *         或 VS2 的 {@code getRenderTransform()}），应直接读取该当帧位姿而非用 {@code partialTick} 重新插值，
         *         以确保与已写入深度缓冲的方块几何在任意帧率及 {@code /tick freeze} 下严格零帧差对齐。</li>
         * </ul>
         * <p>
         * 调用前框架会先执行 {@link RenderPose#reset()}，实现方仅需写入变更字段。
         * <p>
         * <b>调用线程：</b>仅限客户端渲染主线程。
         *
         * @param level       当前活跃客户端世界（不可为 {@code null}）
         * @param partialTick 当前帧部分刻（参考值，范围 {@code [0, 1]}）
         * @param out         调用方复用的可变位姿输出载体（不可为 {@code null}）
         * @return 成功填充有效渲染位姿返回 {@code true}；子空间已卸载/不可用或不支持红热渲染返回 {@code false}
         */
        default boolean fillRenderPose(
            @NotNull Level level,
            float partialTick,
            @NotNull RenderPose out
        ) {
            return false;
        }
    }

    /**
     * 渲染帧可复用的纯 Java 刚体+缩放位姿载体（零每帧堆分配、无第三方数学库依赖）。
     * <p>
     * 坐标变换定义严格为（局部枢轴偏移 → 局部三轴缩放 → Hamilton 主动旋转 → 世界平移）：
     * <pre>{@code
     * world = worldPos + rotation * ((local - localPivot) * scale)
     * }</pre>
     * 其中四元数 {@code (rotX, rotY, rotZ, rotW)} 为局部→世界主动旋转的 Hamilton 单位四元数（{@code rotW} 为实部）。
     * 缩放分量 {@code scaleX/Y/Z} 必须为正有限实数（建议范围 {@code [1e-3, 1e4]}）。
     */
    final class RenderPose {
        /** 局部存储空间旋转/缩放枢轴坐标（单位：格）。 */
        public double localPivotX, localPivotY, localPivotZ;
        /** 枢轴对应的世界空间位置坐标（单位：格）。 */
        public double worldPosX, worldPosY, worldPosZ;
        /** 局部→世界主动旋转 Hamilton 四元数分量 {@code (x, y, z, w)}。 */
        public double rotX, rotY, rotZ, rotW = 1.0;
        /** 局部三轴正缩放系数（默认均为 {@code 1.0}）。 */
        public double scaleX = 1.0, scaleY = 1.0, scaleZ = 1.0;

        /** 重置为恒等位姿（零枢轴、零平移、单位四元数、单位缩放）。 */
        public @NotNull RenderPose reset() {
            localPivotX = localPivotY = localPivotZ = 0.0;
            worldPosX = worldPosY = worldPosZ = 0.0;
            rotX = rotY = rotZ = 0.0;
            rotW = 1.0;
            scaleX = scaleY = scaleZ = 1.0;
            return this;
        }

        /** 设置局部存储空间枢轴坐标（单位：格）。 */
        public @NotNull RenderPose setLocalPivot(double x, double y, double z) {
            this.localPivotX = x;
            this.localPivotY = y;
            this.localPivotZ = z;
            return this;
        }

        /** 设置枢轴对应的世界空间坐标（单位：格）。 */
        public @NotNull RenderPose setWorldPos(double x, double y, double z) {
            this.worldPosX = x;
            this.worldPosY = y;
            this.worldPosZ = z;
            return this;
        }

        /** 设置局部→世界主动旋转 Hamilton 四元数 {@code (x, y, z, w)}。 */
        public @NotNull RenderPose setRotation(double x, double y, double z, double w) {
            this.rotX = x;
            this.rotY = y;
            this.rotZ = z;
            this.rotW = w;
            return this;
        }

        /** 设置局部三轴缩放系数（必须为正有限实数）。 */
        public @NotNull RenderPose setScale(double sx, double sy, double sz) {
            this.scaleX = sx;
            this.scaleY = sy;
            this.scaleZ = sz;
            return this;
        }

        /** 设置均匀三轴缩放系数（必须为正有限实数）。 */
        public @NotNull RenderPose setUniformScale(double scale) {
            this.scaleX = scale;
            this.scaleY = scale;
            this.scaleZ = scale;
            return this;
        }

        /** 一次性设置刚体位姿（缩放重置为 {@code (1, 1, 1)}）。 */
        public @NotNull RenderPose setRigid(
            double localPivotX, double localPivotY, double localPivotZ,
            double worldPosX, double worldPosY, double worldPosZ,
            double rotX, double rotY, double rotZ, double rotW
        ) {
            this.localPivotX = localPivotX;
            this.localPivotY = localPivotY;
            this.localPivotZ = localPivotZ;
            this.worldPosX = worldPosX;
            this.worldPosY = worldPosY;
            this.worldPosZ = worldPosZ;
            this.rotX = rotX;
            this.rotY = rotY;
            this.rotZ = rotZ;
            this.rotW = rotW;
            this.scaleX = 1.0;
            this.scaleY = 1.0;
            this.scaleZ = 1.0;
            return this;
        }

        /** 从另一份位姿深拷贝全部字段（零堆分配）。 */
        public @NotNull RenderPose copyFrom(@NotNull RenderPose other) {
            this.localPivotX = other.localPivotX;
            this.localPivotY = other.localPivotY;
            this.localPivotZ = other.localPivotZ;
            this.worldPosX = other.worldPosX;
            this.worldPosY = other.worldPosY;
            this.worldPosZ = other.worldPosZ;
            this.rotX = other.rotX;
            this.rotY = other.rotY;
            this.rotZ = other.rotZ;
            this.rotW = other.rotW;
            this.scaleX = other.scaleX;
            this.scaleY = other.scaleY;
            this.scaleZ = other.scaleZ;
            return this;
        }

        /**
         * 使用当前位姿将局部存储空间点变换至世界空间坐标。
         *
         * @param localX 局部 X 坐标（格）
         * @param localY 局部 Y 坐标（格）
         * @param localZ 局部 Z 坐标（格）
         * @return 世界空间点坐标（格）
         */
        public @NotNull Vec3 transformPoint(double localX, double localY, double localZ) {
            double sx = (localX - localPivotX) * scaleX;
            double sy = (localY - localPivotY) * scaleY;
            double sz = (localZ - localPivotZ) * scaleZ;
            double tx = 2.0 * (rotY * sz - rotZ * sy);
            double ty = 2.0 * (rotZ * sx - rotX * sz);
            double tz = 2.0 * (rotX * sy - rotY * sx);
            double rx = sx + rotW * tx + (rotY * tz - rotZ * ty);
            double ry = sy + rotW * ty + (rotZ * tx - rotX * tz);
            double rz = sz + rotW * tz + (rotX * ty - rotY * tx);
            return new Vec3(worldPosX + rx, worldPosY + ry, worldPosZ + rz);
        }

        /**
         * 使用当前位姿将局部存储空间点变换至世界空间坐标。
         *
         * @param localPoint 局部空间点（不可为 {@code null}）
         * @return 世界空间点坐标（格）
         */
        public @NotNull Vec3 transformPoint(@NotNull Vec3 localPoint) {
            return transformPoint(localPoint.x, localPoint.y, localPoint.z);
        }
    }
}
