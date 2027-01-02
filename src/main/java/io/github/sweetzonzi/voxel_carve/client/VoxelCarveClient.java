package io.github.sweetzonzi.voxel_carve.client;

import io.github.sweetzonzi.voxel_carve.client.physicsmod.DebrisHeatRenderer;
import io.github.sweetzonzi.voxel_carve.client.yuushya.YuushyaLocalModel;
import net.minecraft.client.renderer.block.BlockModelShaper;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.client.resources.model.ModelResourceLocation;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.client.event.ModelEvent;
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.ModList;
import org.jetbrains.annotations.NotNull;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * 客户端模块注册入口（仅在 {@code Dist.CLIENT} 加载）。
 * <p>
 * 负责注入客户端网络处理器、基于方块注册表精准包装可渲染方块状态模型，
 * 并注册客户端 tick 与红热余温叠画渲染监听。
 */
public final class VoxelCarveClient {

    private VoxelCarveClient() {
    }

    /**
     * 客户端模组构造阶段注册主线程处理器与渲染资源。
     *
     * @param modEventBus 模组事件总线，用于订阅 {@link ModelEvent.ModifyBakingResult}
     */
    public static void init(@NotNull IEventBus modEventBus) {
        ClientVoxelDamage.init();
        if (ModList.get().isLoaded("physicsmod")) modEventBus.addListener(DebrisHeatRenderer::register);
        modEventBus.addListener(VoxelCarveClient::onModifyBakingResult);
        modEventBus.addListener(VoxelCarveClient::onRegisterReloadListeners);
        MinecraftForge.EVENT_BUS.register(ClientVoxelDamage.INSTANCE);
        MinecraftForge.EVENT_BUS.register(VoxelHeatOverlayRenderer.INSTANCE);
        MinecraftForge.EVENT_BUS.register(VoxelDeferredHeatRenderer.INSTANCE);
    }

    private static void onRegisterReloadListeners(RegisterClientReloadListenersEvent event) {
        event.registerReloadListener((ResourceManagerReloadListener) rm ->
            VoxelDeferredHeatRenderer.INSTANCE.reloadShaders()
        );
    }

    /**
     * 模型烘焙线程遍历已注册方块的每个 {@link RenderShape#MODEL} 方块状态，按 {@link BlockModelShaper#stateToModelLocation}
     * 精准包装为 {@link VoxelDamageBakedModel}（跳过空气、方块实体特殊渲染器、物品与独立模型）。
     * @param event 当前资源重载的模型集合
     */
    private static void onModifyBakingResult(ModelEvent.ModifyBakingResult event) {
        boolean yuushya = ModList.get().isLoaded("yuushya");
        if (yuushya) YuushyaLocalModel.splitColumns(event);
        Map<ResourceLocation, BakedModel> bakedModels = event.getModels();
        IdentityHashMap<BakedModel, VoxelDamageBakedModel> sharedWrappers = new IdentityHashMap<>();

        for (Block block : BuiltInRegistries.BLOCK) {
            for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                if (state.isAir() || state.getRenderShape() != RenderShape.MODEL) continue;
                ModelResourceLocation loc = BlockModelShaper.stateToModelLocation(state);
                BakedModel original = bakedModels.get(loc);
                if (original == null || original.isCustomRenderer() || original instanceof VoxelDamageBakedModel) {
                    continue;
                }
                bakedModels.put(loc, sharedWrappers.computeIfAbsent(original, VoxelDamageBakedModel::new));
            }
        }
        if (yuushya) YuushyaLocalModel.onBake(event);
    }
}
