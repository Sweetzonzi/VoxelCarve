package io.github.sweetzonzi.voxel_carve;

import io.github.sweetzonzi.voxel_carve.client.VoxelCarveClient;
import io.github.sweetzonzi.voxel_carve.compat.yuushya.YuushyaExclusionPack;
import io.github.sweetzonzi.voxel_carve.compat.yuushya.YuushyaPartBlock;
import io.github.sweetzonzi.voxel_carve.config.VoxelCarveClientConfig;
import io.github.sweetzonzi.voxel_carve.config.VoxelCarveServerConfig;
import io.github.sweetzonzi.voxel_carve.core.TerrainVoxelDamageEvents;
import io.github.sweetzonzi.voxel_carve.network.SectionVoxelDamagePayload;
import io.github.sweetzonzi.voxel_carve.network.SectionVoxelOpsPayload;
import io.github.sweetzonzi.voxel_carve.network.VoxelCarveNetwork;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLEnvironment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * VoxelCarve 独立地形 {@code 16×16×16} 微体素破坏库模组入口（1.20.1 Forge）。
 * <p>
 * 负责在模组构造阶段注册：
 * <ul>
 *     <li>服务端世界规则配置（{@link VoxelCarveServerConfig}）与客户端渲染配置（{@link VoxelCarveClientConfig}）；</li>
 *     <li>Forge {@code SimpleChannel} 服务端到客户端网络通道（{@link SectionVoxelDamagePayload}、{@link SectionVoxelOpsPayload}）；</li>
 *     <li>服务端生命周期事件总线监听（{@link TerrainVoxelDamageEvents}，含区块 NBT 持久化与恢复调度）与仅客户端初始化（{@link VoxelCarveClient}）。</li>
 * </ul>
 * <p>
 * <b>线程安全：</b>构造与事件注册由 Forge 在模组加载线程调用；公开常量字段初始化后只读，任意线程可安全读取。
 */
@Mod(VoxelCarve.MOD_ID)
public final class VoxelCarve {

    /** 模组唯一标识符（{@code "voxel_carve"}）。 */
    public static final String MOD_ID = "voxel_carve";

    /** 模组共享 SLF4J 日志记录器（任意线程安全）。 */
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    /**
     * Forge 加载线程注册网络、配置与可选的 Yuushya 方块和数据包。
     */
    @SuppressWarnings("removal")
    public VoxelCarve() {
        IEventBus modEventBus = FMLJavaModLoadingContext.get().getModEventBus();
        VoxelCarveNetwork.register();

        ModLoadingContext.get().registerConfig(ModConfig.Type.SERVER, VoxelCarveServerConfig.SPEC);
        ModLoadingContext.get().registerConfig(ModConfig.Type.CLIENT, VoxelCarveClientConfig.SPEC);

        MinecraftForge.EVENT_BUS.register(TerrainVoxelDamageEvents.class);

        if (ModList.get().isLoaded("yuushya")) {
            YuushyaPartBlock.register(modEventBus);
            modEventBus.addListener(YuushyaExclusionPack::register);
        }
        if (FMLEnvironment.dist == Dist.CLIENT) {
            VoxelCarveClient.init(modEventBus);
        }

        if (ModList.get().isLoaded("valkyrienskies")) {
            try {
                io.github.sweetzonzi.voxel_carve.compat.vs2.VS2Compat.init(FMLEnvironment.dist == Dist.CLIENT);
            } catch (Throwable t) {
                LOGGER.warn("Failed to initialize optional Valkyrien Skies 2 compatibility; falling back to default behavior", t);
            }
        }
    }
}
