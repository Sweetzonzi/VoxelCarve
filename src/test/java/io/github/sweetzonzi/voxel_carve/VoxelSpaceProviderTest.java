package io.github.sweetzonzi.voxel_carve;

import io.github.sweetzonzi.voxel_carve.api.TerrainVoxelDamage;
import io.github.sweetzonzi.voxel_carve.api.VoxelSpace;
import io.github.sweetzonzi.voxel_carve.api.VoxelSpaceProvider;
import io.github.sweetzonzi.voxel_carve.core.VoxelSpaceRegistry;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 校验 {@link VoxelSpaceProvider} 与 {@link VoxelSpaceRegistry} 的多提供者注册、优先顺序、异常隔离、
 * 非法返回值降级与默认 8 角点 {@link VoxelSpaceProvider.ChunkTransform#toWorldBounds} 几何精度。
 */
class VoxelSpaceProviderTest {

    private final List<VoxelSpaceProvider> registered = new ArrayList<>();

    /** 验证远端存储坐标、非均匀缩放与旋转的可逆性以及快照隔离（测试线程）。 */
    @Test
    void logicalPoseRoundTripsPositionsAndVectors() {
        var pose = new VoxelSpaceProvider.RenderPose()
            .setLocalPivot(-28669950.5, 128.5, 12290046.5)
            .setWorldPos(17, 75, -11)
            .setScale(0.5, 2, 3)
            .setRotation(0, 1, 0, 1);
        var space = new VoxelSpace((level, x, z) -> null, "test", new AABB(0, 0, -30, 30, 100, 0), pose);
        pose.reset();
        Vec3 local = new Vec3(-28669949.5, 128.75, 12290046.0);
        Vec3 world = new Vec3(15.5, 75.5, -11.5);
        assertEquals(0, world.distanceTo(space.toWorld(local)), 1e-8);
        assertEquals(0, local.distanceTo(space.toLocal(world)), 1e-8);
        Vec3 velocity = new Vec3(1, 0.25, -0.5);
        assertEquals(0, new Vec3(-1.5, 0.5, -0.5).distanceTo(space.toWorldVector(velocity)), 1e-9);
        assertEquals(0, velocity.distanceTo(space.toLocalVector(space.toWorldVector(velocity))), 1e-9);
    }

    private VoxelSpaceProvider track(VoxelSpaceProvider provider) {
        registered.add(provider);
        TerrainVoxelDamage.registerSpaceProvider(provider);
        return provider;
    }

    @AfterEach
    void cleanup() {
        for (VoxelSpaceProvider provider : registered) {
            TerrainVoxelDamage.unregisterSpaceProvider(provider);
        }
        registered.clear();
    }

    @Test
    void supportsMultipleProvidersWithPriorityAndIndependentUnregister() {
        VoxelSpaceProvider.ChunkTransform firstTransform = p -> p.add(100.0, 0.0, 0.0);
        VoxelSpaceProvider.ChunkTransform secondTransform = p -> p.add(200.0, 0.0, 0.0);

        VoxelSpaceProvider first = track((level, cx, cz) -> cx == 50 ? firstTransform : null);
        // 幂等重复注册不得改变行为或产生残留副本
        TerrainVoxelDamage.registerSpaceProvider(first);
        VoxelSpaceProvider second = track((level, cx, cz) -> cx >= 50 ? secondTransform : null);

        assertTrue(VoxelSpaceRegistry.hasProviders());
        // 命中重叠区块时按注册顺序返回首个非 null 句柄
        assertSame(firstTransform, VoxelSpaceRegistry.resolveChunk(null, 50, 0));
        // 仅第二个提供者覆盖的区块正常命中
        assertSame(secondTransform, VoxelSpaceRegistry.resolveChunk(null, 51, 0));
        // 普通地形区块返回 null
        assertNull(VoxelSpaceRegistry.resolveChunk(null, 0, 0));

        // 注销第一个提供者不得误伤第二个提供者
        TerrainVoxelDamage.unregisterSpaceProvider(first);
        assertSame(secondTransform, VoxelSpaceRegistry.resolveChunk(null, 50, 0));

        TerrainVoxelDamage.unregisterSpaceProvider(second);
        assertFalse(VoxelSpaceRegistry.hasProviders());
        assertNull(VoxelSpaceRegistry.resolveChunk(null, 50, 0));
    }

    @Test
    void isolatesThrowingProviderAndFallsBackToSubsequentProviders() {
        VoxelSpaceProvider.ChunkTransform healthyTransform = p -> p.subtract(16000.0, 0.0, 0.0);
        Collection<ServerPlayer> expectedPlayers = Collections.emptyList();

        track(new VoxelSpaceProvider() {
            @Override
            public @Nullable ChunkTransform resolveChunk(@NotNull Level level, int chunkX, int chunkZ) {
                throw new IllegalStateException("simulated resolveChunk failure");
            }

            @Override
            public @Nullable Collection<ServerPlayer> getTrackingPlayers(
                @NotNull ServerLevel level,
                @NotNull ChunkPos chunkPos
            ) {
                throw new IllegalStateException("simulated getTrackingPlayers failure");
            }
        });
        track(new VoxelSpaceProvider() {
            @Override
            public @Nullable ChunkTransform resolveChunk(@NotNull Level level, int chunkX, int chunkZ) {
                return chunkX == 1000 ? healthyTransform : null;
            }

            @Override
            public @Nullable Collection<ServerPlayer> getTrackingPlayers(
                @NotNull ServerLevel level,
                @NotNull ChunkPos chunkPos
            ) {
                return chunkPos.x == 1000 ? expectedPlayers : null;
            }
        });

        assertSame(healthyTransform, VoxelSpaceRegistry.resolveChunk(null, 1000, 0));
        assertNull(VoxelSpaceRegistry.resolveChunk(null, 0, 0));
        assertSame(expectedPlayers, VoxelSpaceRegistry.getTrackingPlayers(null, new ChunkPos(1000, 0)));
        assertNull(VoxelSpaceRegistry.getTrackingPlayers(null, new ChunkPos(0, 0)));
    }

    @Test
    void protectsAgainstInvalidOrThrowingTransformOutputs() {
        Vec3 inputPoint = new Vec3(10.5, 64.5, -3.5);
        AABB inputBox = new AABB(10.0, 64.0, -4.0, 11.0, 65.0, -3.0);

        VoxelSpaceProvider.ChunkTransform throwing = p -> {
            throw new RuntimeException("boom");
        };
        VoxelSpaceProvider.ChunkTransform returnsNull = p -> null;
        VoxelSpaceProvider.ChunkTransform returnsNaN = p -> new Vec3(Double.NaN, 0.0, 0.0);
        VoxelSpaceProvider.ChunkTransform returnsInf = p -> new Vec3(0.0, Double.POSITIVE_INFINITY, 0.0);
        VoxelSpaceProvider.ChunkTransform returnsNullBox = new VoxelSpaceProvider.ChunkTransform() {
            @Override
            public @NotNull Vec3 toWorld(@NotNull Vec3 localPoint) {
                return localPoint;
            }

            @Override
            public @NotNull AABB toWorldBounds(@NotNull AABB localBox) {
                return null;
            }
        };

        assertSame(inputPoint, VoxelSpaceRegistry.toWorldSafe(throwing, inputPoint));
        assertSame(inputPoint, VoxelSpaceRegistry.toWorldSafe(returnsNull, inputPoint));
        assertSame(inputPoint, VoxelSpaceRegistry.toWorldSafe(returnsNaN, inputPoint));
        assertSame(inputPoint, VoxelSpaceRegistry.toWorldSafe(returnsInf, inputPoint));
        assertSame(inputPoint, VoxelSpaceRegistry.toWorldSafe(VoxelSpaceProvider.ChunkTransform.IDENTITY, inputPoint));

        assertSame(inputBox, VoxelSpaceRegistry.toWorldBoundsSafe(throwing, inputBox));
        assertSame(inputBox, VoxelSpaceRegistry.toWorldBoundsSafe(returnsNull, inputBox));
        assertSame(inputBox, VoxelSpaceRegistry.toWorldBoundsSafe(returnsNaN, inputBox));
        assertSame(inputBox, VoxelSpaceRegistry.toWorldBoundsSafe(returnsNullBox, inputBox));
        assertSame(inputBox, VoxelSpaceRegistry.toWorldBoundsSafe(VoxelSpaceProvider.ChunkTransform.IDENTITY, inputBox));
    }

    @Test
    void defaultToWorldBoundsAccuratelyEnclosesRotatedAndTranslatedBox() {
        // 45° 绕 Y 轴旋转 + 平移 (+100, +10, -50)
        double cos45 = Math.cos(Math.PI / 4.0);
        double sin45 = Math.sin(Math.PI / 4.0);
        VoxelSpaceProvider.ChunkTransform rot45 = p -> {
            double rx = p.x * cos45 - p.z * sin45;
            double rz = p.x * sin45 + p.z * cos45;
            return new Vec3(rx + 100.0, p.y + 10.0, rz - 50.0);
        };

        AABB unitCentered = new AABB(-0.5, 0.0, -0.5, 0.5, 1.0, 0.5);
        AABB bounds45 = rot45.toWorldBounds(unitCentered);
        double halfDiag = Math.sqrt(0.5);
        assertEquals(100.0 - halfDiag, bounds45.minX, 1e-9);
        assertEquals(100.0 + halfDiag, bounds45.maxX, 1e-9);
        assertEquals(10.0, bounds45.minY, 1e-9);
        assertEquals(11.0, bounds45.maxY, 1e-9);
        assertEquals(-50.0 - halfDiag, bounds45.minZ, 1e-9);
        assertEquals(-50.0 + halfDiag, bounds45.maxZ, 1e-9);

        // 90° 绕 Y 轴旋转长方体 [0..2] x [1..3] x [0..1] -> X 与 Z 边长互换
        VoxelSpaceProvider.ChunkTransform rot90 = p -> new Vec3(-p.z, p.y, p.x);
        AABB rect = new AABB(0.0, 1.0, 0.0, 2.0, 3.0, 1.0);
        AABB bounds90 = rot90.toWorldBounds(rect);
        assertEquals(-1.0, bounds90.minX, 1e-9);
        assertEquals(0.0, bounds90.maxX, 1e-9);
        assertEquals(1.0, bounds90.minY, 1e-9);
        assertEquals(3.0, bounds90.maxY, 1e-9);
        assertEquals(0.0, bounds90.minZ, 1e-9);
        assertEquals(2.0, bounds90.maxZ, 1e-9);
    }

    @Test
    void renderPoseValidationNormalizesQuaternionResetsDirtyFieldsAndRejectsInvalidScale() {
        VoxelSpaceProvider.RenderPose pose = new VoxelSpaceProvider.RenderPose();
        // 预设脏缩放与脏平移，验证 fillRenderPoseSafe 会先 reset()
        pose.setScale(5.0, 5.0, 5.0).setWorldPos(999.0, 999.0, 999.0);

        VoxelSpaceProvider.ChunkTransform unnormalizedRot = new VoxelSpaceProvider.ChunkTransform() {
            @Override
            public @NotNull Vec3 toWorld(@NotNull Vec3 localPoint) {
                return localPoint;
            }

            @Override
            public @NotNull Object spaceKey() {
                return "ship-1";
            }

            @Override
            public boolean fillRenderPose(@NotNull Level level, float partialTick, @NotNull VoxelSpaceProvider.RenderPose out) {
                // 绕 Y 轴 +90° 的未归一化四元数 (0, sin45, 0, cos45) * 2
                double s = Math.sqrt(2.0);
                out.setLocalPivot(16000.0, 64.0, 0.0)
                    .setWorldPos(10.0, 70.0, -20.0)
                    .setRotation(0.0, s, 0.0, s);
                // 故意不设置 scale，验证 reset() 已将其清回 (1, 1, 1)
                return true;
            }
        };
        VoxelSpaceProvider provider = track((lvl, cx, cz) -> cx == 1000 ? unnormalizedRot : null);

        assertTrue(VoxelSpaceRegistry.fillRenderPoseSafe(provider, unnormalizedRot, null, 0.5f, pose));
        assertEquals(1.0, pose.scaleX, 1e-9);
        assertEquals(1.0, pose.scaleY, 1e-9);
        assertEquals(1.0, pose.scaleZ, 1e-9);
        double qLen = Math.sqrt(pose.rotX * pose.rotX + pose.rotY * pose.rotY + pose.rotZ * pose.rotZ + pose.rotW * pose.rotW);
        assertEquals(1.0, qLen, 1e-9, "未归一化四元数应被原地归一化");
        // (16002, 65, 0) - pivot(16000, 64, 0) = (2, 1, 0)；绕 Y 轴 +90° 得 (0, 1, -2)；加 worldPos(10, 70, -20) = (10, 71, -22)
        Vec3 mapped = pose.transformPoint(16002.0, 65.0, 0.0);
        assertEquals(10.0, mapped.x, 1e-9);
        assertEquals(71.0, mapped.y, 1e-9);
        assertEquals(-22.0, mapped.z, 1e-9);

        // 注销提供者后必须安全返回 false
        TerrainVoxelDamage.unregisterSpaceProvider(provider);
        assertFalse(VoxelSpaceRegistry.fillRenderPoseSafe(provider, unnormalizedRot, null, 0.5f, pose));

        // 极端缩放、零四元数与 NaN 必须被拒绝
        assertFalse(VoxelSpaceRegistry.validateAndNormalizePose(new VoxelSpaceProvider.RenderPose().setUniformScale(1e-6)));
        assertFalse(VoxelSpaceRegistry.validateAndNormalizePose(new VoxelSpaceProvider.RenderPose().setUniformScale(1e6)));
        assertFalse(VoxelSpaceRegistry.validateAndNormalizePose(new VoxelSpaceProvider.RenderPose().setRotation(0, 0, 0, 0)));
        assertFalse(VoxelSpaceRegistry.validateAndNormalizePose(new VoxelSpaceProvider.RenderPose().setWorldPos(Double.NaN, 0, 0)));
    }
}
