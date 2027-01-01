package io.github.sweetzonzi.voxel_carve.compat.vs2;

import io.github.sweetzonzi.voxel_carve.VoxelCarve;
import io.github.sweetzonzi.voxel_carve.api.TerrainVoxelDamage;

/**
 * Valkyrien Skies 2（1.20.1 Forge）可选内置兼容初始化入口（零硬依赖）。
 * <p>
 * 仅在 {@code ModList.get().isLoaded("valkyrienskies")} 为真时由 {@link VoxelCarve} 惰性触发加载：
 * <ul>
 *     <li>注册 {@link VS2SpaceProvider}，提供船厂区块的世界坐标映射与客户端渲染插值位姿；</li>
 *     <li>注册 {@link VS2MoveDamageTransfer} 的 {@code VSAssemblyEvents} 监听，在船体组装与自动断裂拆分时
 *         同步搬运微体素损伤并清理源侧残留；</li>
 *     <li>客户端初始化 {@link VS2ClientCompat}，在船体离场或船厂区块被 VS2 私有卸载路径移除时
 *         调用 {@link TerrainVoxelDamage#clearClientChunk} 防止客户端损伤与红热缓存泄漏。</li>
 * </ul>
 */
public final class VS2Compat {

    private static boolean initialized = false;

    private VS2Compat() {
    }

    /**
     * 初始化 Valkyrien Skies 2 可选兼容模块（幂等）。
     *
     * @param isClient 当前运行环境是否为客户端
     */
    public static void init(boolean isClient) {
        if (initialized) return;
        initialized = true;

        TerrainVoxelDamage.registerSpaceProvider(VS2SpaceProvider.INSTANCE);
        VS2MoveDamageTransfer.registerAssemblyEvents();
        if (isClient) {
            VS2ClientCompat.init();
        }
        VoxelCarve.LOGGER.info("VoxelCarve built-in Valkyrien Skies 2 compatibility enabled");
    }
}
