package io.github.sweetzonzi.voxel_carve.compat.vs2;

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
import org.valkyrienskies.core.api.ships.ClientShip;
import org.valkyrienskies.core.api.ships.Ship;
import org.valkyrienskies.core.api.ships.properties.ShipTransform;
import org.valkyrienskies.core.api.world.ShipWorld;
import org.valkyrienskies.mod.api.ValkyrienSkies;

import java.util.function.Consumer;

/**
 * Valkyrien Skies 2（1.20.1 Forge）可选内置 {@link VoxelSpaceProvider} 实现。
 * <p>
 * 仅在检测到 {@code valkyrienskies} 模组已加载时由 {@link VS2Compat} 惰性注册，绝不引入运行时硬依赖或 Mixin：
 * <ul>
 *     <li>通过 {@link ValkyrienSkies#isChunkInShipyard(Level, int, int)} 快速过滤常规世界区块；</li>
 *     <li>通过 {@link ShipWorld#getLoadedShips()} 解析已加载船体，将船厂存储坐标映射至真实世界坐标；</li>
 *     <li>客户端渲染期通过 {@link ClientShip#getRenderTransform()} 读取当前帧平滑插值位姿，
 *         驱动延迟红热着色器与传统叠画渲染器紧贴旋转/平移/缩放中的船体表面。</li>
 * </ul>
 * <p>
 * VS2 自身已通过 {@code ChunkMap} Mixin 接管船厂区块的 {@code ChunkWatchEvent.Watch} 与
 * {@code PacketDistributor.TRACKING_CHUNK}，因此本提供者无需覆写 {@link #getTrackingPlayers}。
 */
final class VS2SpaceProvider implements VoxelSpaceProvider {

    static final VS2SpaceProvider INSTANCE = new VS2SpaceProvider();

    private VS2SpaceProvider() {
    }

    @Override
    public @Nullable VoxelSpace snapshot(ServerLevel level, Object key) {
        ShipWorld world = ValkyrienSkies.getShipWorld(level);
        if (world == null || !(key instanceof Long id)) return null;
        Ship ship = world.getLoadedShips().getById(id);
        if (ship == null || !ship.getChunkClaimDimension().equals(ValkyrienSkies.getDimensionId(level))) return null;
        RenderPose pose = new RenderPose();
        copyPose(ship.getTransform(), pose);
        return new VoxelSpace(this, key, ValkyrienSkies.toMinecraft(ship.getWorldAABB()), pose);
    }

    @Override
    public void collectIntersecting(ServerLevel level, AABB bounds, Consumer<VoxelSpace> result) {
        for (Ship ship : ValkyrienSkies.getShipsIntersecting(level, ValkyrienSkies.toJOML(bounds))) {
            VoxelSpace space = snapshot(level, ship.getId());
            if (space != null) result.accept(space);
        }
    }

    /**
     * 读取船体变换（服务端主线程或客户端渲染线程）。
     * @param transform 当前船体变换
     * @param out 接收位姿的容器
     */
    private static void copyPose(ShipTransform transform, RenderPose out) {
        Vector3dc worldPos = transform.getPositionInWorld();
        Vector3dc localPivot = transform.getPositionInShip();
        Quaterniondc rot = transform.getShipToWorldRotation();
        Vector3dc scale = transform.getShipToWorldScaling();
        out.setLocalPivot(localPivot.x(), localPivot.y(), localPivot.z())
            .setWorldPos(worldPos.x(), worldPos.y(), worldPos.z())
            .setRotation(rot.x(), rot.y(), rot.z(), rot.w())
            .setScale(scale.x(), scale.y(), scale.z());
    }

    @Override
    public @Nullable ChunkTransform resolveChunk(@NotNull Level level, int chunkX, int chunkZ) {
        if (!ValkyrienSkies.isChunkInShipyard(level, chunkX, chunkZ)) return null;
        ShipWorld shipWorld = ValkyrienSkies.getShipWorld(level);
        if (shipWorld == null) return null;
        String dimId = ValkyrienSkies.getDimensionId(level);
        if (dimId == null) return null;
        Ship ship = shipWorld.getLoadedShips().getByChunkPos(chunkX, chunkZ, dimId);
        if (ship == null && !level.isClientSide()) {
            ship = shipWorld.getAllShips().getByChunkPos(chunkX, chunkZ, dimId);
        }
        if (ship == null) return null;
        return new VS2ChunkTransform(ship.getId(), ship, dimId);
    }

    private static final class VS2ChunkTransform implements ChunkTransform {
        private final long shipId;
        private final Ship ship;
        private final String dimensionId;

        VS2ChunkTransform(long shipId, Ship ship, String dimensionId) {
            this.shipId = shipId;
            this.ship = ship;
            this.dimensionId = dimensionId;
        }

        @Override
        public @NotNull Vec3 toWorld(@NotNull Vec3 localPos) {
            ShipTransform transform = (ship instanceof ClientShip clientShip)
                ? clientShip.getRenderTransform()
                : ship.getTransform();
            return transformPoint(transform, localPos);
        }

        @Override
        public @NotNull Object spaceKey() {
            return Long.valueOf(shipId);
        }

        @Override
        public boolean fillRenderPose(@NotNull Level level, float partialTick, @NotNull RenderPose out) {
            ShipWorld shipWorld = ValkyrienSkies.getShipWorld(level);
            if (shipWorld == null) return false;
            Ship liveShip = shipWorld.getLoadedShips().getById(shipId);
            if (liveShip == null && !level.isClientSide()) {
                liveShip = shipWorld.getAllShips().getById(shipId);
            }
            if (liveShip == null) return false;
            if (!dimensionId.equals(liveShip.getChunkClaimDimension())) return false;

            ShipTransform transform = (liveShip instanceof ClientShip clientShip)
                ? clientShip.getRenderTransform()
                : liveShip.getTransform();
            if (transform == null) return false;

            copyPose(transform, out);
            return true;
        }

        private static Vec3 transformPoint(ShipTransform transform, Vec3 localPos) {
            Vector3dc worldPos = transform.getPositionInWorld();
            Vector3dc localPivot = transform.getPositionInShip();
            Quaterniondc rot = transform.getShipToWorldRotation();
            Vector3dc scale = transform.getShipToWorldScaling();

            double sx = (localPos.x - localPivot.x()) * scale.x();
            double sy = (localPos.y - localPivot.y()) * scale.y();
            double sz = (localPos.z - localPivot.z()) * scale.z();

            double qx = rot.x(), qy = rot.y(), qz = rot.z(), qw = rot.w();
            double normSq = qx * qx + qy * qy + qz * qz + qw * qw;
            if (normSq > 1.0e-12 && Math.abs(normSq - 1.0) > 1.0e-6) {
                double inv = 1.0 / Math.sqrt(normSq);
                qx *= inv;
                qy *= inv;
                qz *= inv;
                qw *= inv;
            }
            double tx = 2.0 * (qy * sz - qz * sy);
            double ty = 2.0 * (qz * sx - qx * sz);
            double tz = 2.0 * (qx * sy - qy * sx);
            double rx = sx + qw * tx + (qy * tz - qz * ty);
            double ry = sy + qw * ty + (qz * tx - qx * tz);
            double rz = sz + qw * tz + (qx * ty - qy * tx);
            return new Vec3(worldPos.x() + rx, worldPos.y() + ry, worldPos.z() + rz);
        }
    }
}
