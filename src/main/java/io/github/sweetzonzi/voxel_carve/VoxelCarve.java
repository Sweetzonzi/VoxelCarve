package io.github.sweetzonzi.voxel_carve;

import io.github.sweetzonzi.voxel_carve.client.VoxelCarveClient;
import io.github.sweetzonzi.voxel_carve.compat.yuushya.YuushyaExclusionPack;
import io.github.sweetzonzi.voxel_carve.compat.yuushya.YuushyaPartBlock;
import io.github.sweetzonzi.voxel_carve.config.VoxelCarveClientConfig;
import io.github.sweetzonzi.voxel_carve.config.VoxelCarveServerConfig;
import io.github.sweetzonzi.voxel_carve.core.ChunkVoxelDamage;
import io.github.sweetzonzi.voxel_carve.core.TerrainVoxelDamageEvents;
import io.github.sweetzonzi.voxel_carve.network.SectionVoxelDamagePayload;
import io.github.sweetzonzi.voxel_carve.network.SectionVoxelOpsPayload;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.attachment.AttachmentType;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;
import net.neoforged.neoforge.registries.NeoForgeRegistries;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * VoxelCarve 独立地形 {@code 16×16×16} 微体素破坏库模组入口。
 * <p>
 * 负责在模组构造阶段注册：
 * <ul>
 *     <li>区块微体素损伤附件 {@link #CHUNK_VOXEL_DAMAGE}（随区块 NBT 持久化）；</li>
 *     <li>服务端世界规则配置（{@link VoxelCarveServerConfig}）与客户端渲染配置（{@link VoxelCarveClientConfig}）；</li>
 *     <li>服务端到客户端的网络同步载荷（{@link SectionVoxelDamagePayload}、{@link SectionVoxelOpsPayload}）；</li>
 *     <li>服务端生命周期事件总线监听（{@link TerrainVoxelDamageEvents}）与仅客户端初始化（{@link VoxelCarveClient}）。</li>
 * </ul>
 * <p>
 * <b>线程安全：</b>构造与事件注册由 NeoForge 在模组加载线程调用；公开常量字段初始化后只读，任意线程可安全读取。
 */
@Mod(VoxelCarve.MOD_ID)
public final class VoxelCarve {

    /** 模组唯一标识符（{@code "voxel_carve"}）。 */
    public static final String MOD_ID = "voxel_carve";

    /** 模组共享 SLF4J 日志记录器（任意线程安全）。 */
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    /** NeoForge 区块/实体附件延迟注册表。 */
    public static final DeferredRegister<AttachmentType<?>> ATTACHMENTS =
        DeferredRegister.create(NeoForgeRegistries.ATTACHMENT_TYPES, MOD_ID);

    /**
     * 挂载于 {@code LevelChunk} 上的微体素损伤持久化附件类型。
     * <p>
     * 附件使用 {@link ChunkVoxelDamage#CODEC} 随区块存档序列化与反序列化；主线程读写。
     */
    public static final DeferredHolder<AttachmentType<?>, AttachmentType<ChunkVoxelDamage>> CHUNK_VOXEL_DAMAGE =
        ATTACHMENTS.register("chunk_voxel_damage", () ->
            AttachmentType.builder(() -> new ChunkVoxelDamage())
                .serialize(ChunkVoxelDamage.CODEC)
                .build()
        );

    /**
     * NeoForge 加载线程通过 FML 构造模组入口并注册可选兼容。
     *
     * @param modEventBus  模组生命周期事件总线
     * @param modContainer 当前模组容器（用于注册服务端与客户端配置）
     */
    public VoxelCarve(IEventBus modEventBus, ModContainer modContainer) {
        ATTACHMENTS.register(modEventBus);
        modEventBus.addListener(this::onRegisterPayloads);

        modContainer.registerConfig(ModConfig.Type.SERVER, VoxelCarveServerConfig.SPEC);
        modContainer.registerConfig(ModConfig.Type.CLIENT, VoxelCarveClientConfig.SPEC);

        NeoForge.EVENT_BUS.register(TerrainVoxelDamageEvents.class);

        if (ModList.get().isLoaded("yuushya")) {
            YuushyaPartBlock.register(modEventBus);
            modEventBus.addListener(YuushyaExclusionPack::register);
        }
        if (FMLEnvironment.dist == Dist.CLIENT) {
            VoxelCarveClient.init(modEventBus);
        }

        if (ModList.get().isLoaded("sable")) {
            try {
                io.github.sweetzonzi.voxel_carve.compat.sable.SableCompat.init(FMLEnvironment.dist == Dist.CLIENT);
            } catch (Throwable t) {
                LOGGER.warn("Failed to initialize optional Sable compatibility; falling back to default behavior", t);
            }
        }
    }

    /**
     * 加载线程注册战损快照与操作包。通信双方需要共同识别目标索引的终态位。
     * @param event NeoForge 网络注册事件
     */
    private void onRegisterPayloads(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar registrar = event.registrar("7");
        registrar.playToClient(
            SectionVoxelDamagePayload.TYPE,
            SectionVoxelDamagePayload.STREAM_CODEC,
            SectionVoxelDamagePayload::handleInClient
        );
        registrar.playToClient(
            SectionVoxelOpsPayload.TYPE,
            SectionVoxelOpsPayload.STREAM_CODEC,
            SectionVoxelOpsPayload::handleInClient
        );
    }
}
