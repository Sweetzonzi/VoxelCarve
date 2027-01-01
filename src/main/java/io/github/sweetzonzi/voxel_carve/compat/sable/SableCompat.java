package io.github.sweetzonzi.voxel_carve.compat.sable;

import dev.ryanhcode.sable.api.sublevel.ServerSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.SubLevel;
import dev.ryanhcode.sable.sublevel.plot.PlotChunkHolder;
import io.github.sweetzonzi.voxel_carve.VoxelCarve;
import io.github.sweetzonzi.voxel_carve.api.TerrainVoxelDamage;
import io.github.sweetzonzi.voxel_carve.core.LevelVoxelDamageManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.tick.LevelTickEvent;
import org.jetbrains.annotations.NotNull;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;

/**
 * Sable（1.21.1）可选内置兼容模块入口与服务端追踪快照同步器（无 Mixin、零强制依赖）。
 * <p>
 * 负责：
 * <ol>
 *     <li>注册 {@link SableSpaceProvider} 以支持 Sable 子世界的边界校验、防卡恢复、粒子音效与移动红热；</li>
 *     <li>在服务端 {@link LevelTickEvent.Post} 监测 {@link ServerSubLevel#getTrackingPlayers()} 的新增玩家，
 *         由于 Sable 始终在加入追踪列表的同一路径发送完整区块数据包，此时调用 {@link TerrainVoxelDamage#syncChunkToPlayer}
 *         可严格保证位于区块方块包之后，使重登或新进入视野的玩家正确收到已有微体素损伤；</li>
 *     <li>客户端侧另注册 {@link SableClientCompat} 注入当帧渲染位姿读取器与子世界离场缓存清理。</li>
 * </ol>
 */
public final class SableCompat {

    private static boolean initialized = false;
    private static final WeakHashMap<ServerLevel, Map<UUID, Set<UUID>>> SYNCED_TRACKERS = new WeakHashMap<>();

    private SableCompat() {
    }

    /**
     * 初始化可选 Sable 兼容（幂等；仅应在确认已加载 {@code sable} 模组后调用）。
     *
     * @param isClient 当前是否运行在客户端物理端
     */
    public static synchronized void init(boolean isClient) {
        if (initialized) return;
        initialized = true;
        TerrainVoxelDamage.registerSpaceProvider(new SableSpaceProvider());
        NeoForge.EVENT_BUS.register(SableCompat.class);
        if (isClient) {
            SableClientCompat.init();
        }
        VoxelCarve.LOGGER.info("VoxelCarve optional Sable compatibility enabled");
    }

    @SubscribeEvent
    public static void onServerLevelTickPost(LevelTickEvent.Post event) {
        if (!(event.getLevel() instanceof ServerLevel serverLevel)) return;
        LevelVoxelDamageManager mgr = LevelVoxelDamageManager.getOrNull(serverLevel);
        if (mgr == null || !mgr.hasAnyDamagedBlocks()) {
            // 尚无任何损伤块时仍保持追踪基线为空即可，待产生损伤后新进入玩家或已有玩家均会补齐
            return;
        }
        try {
            syncNewlyTrackingPlayers(serverLevel);
        } catch (Throwable t) {
            VoxelCarve.LOGGER.debug("Sable tracking sync skipped due to error: {}", t.getMessage());
        }
    }

    @SubscribeEvent
    public static void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel serverLevel) {
            SYNCED_TRACKERS.remove(serverLevel);
        }
    }

    private static void syncNewlyTrackingPlayers(@NotNull ServerLevel serverLevel) {
        ServerSubLevelContainer container = SubLevelContainer.getContainer(serverLevel);
        if (container == null) return;

        Map<UUID, Set<UUID>> levelTracked = SYNCED_TRACKERS.computeIfAbsent(serverLevel, k -> new HashMap<>());
        Set<UUID> aliveSubLevels = null;

        for (SubLevel raw : container.getAllSubLevels()) {
            if (!(raw instanceof ServerSubLevel subLevel) || subLevel.isRemoved()) continue;
            UUID subId = subLevel.getUniqueId();
            if (aliveSubLevels == null) aliveSubLevels = new HashSet<>();
            aliveSubLevels.add(subId);

            Collection<UUID> currentTracking = subLevel.getTrackingPlayers();
            if (currentTracking.isEmpty()) {
                levelTracked.remove(subId);
                continue;
            }

            Set<UUID> prevTracking = levelTracked.computeIfAbsent(subId, k -> new HashSet<>());
            // 清理已停止追踪的玩家，确保其再次接近子世界时重新补发快照
            prevTracking.retainAll(currentTracking);

            Collection<PlotChunkHolder> loadedChunks = null;
            for (UUID playerId : currentTracking) {
                if (!prevTracking.add(playerId)) continue;
                ServerPlayer player = serverLevel.getServer().getPlayerList().getPlayer(playerId);
                if (player == null || player.serverLevel() != serverLevel) continue;
                if (loadedChunks == null) {
                    loadedChunks = subLevel.getPlot().getLoadedChunks();
                }
                for (PlotChunkHolder holder : loadedChunks) {
                    LevelChunk chunk = holder.getChunk();
                    if (chunk != null) {
                        TerrainVoxelDamage.syncChunkToPlayer(serverLevel, player, chunk);
                    }
                }
            }
        }

        // 清理已移除或卸载的子世界记录，防止内存泄漏
        if (!levelTracked.isEmpty()) {
            if (aliveSubLevels == null) {
                levelTracked.clear();
            } else {
                Iterator<UUID> it = levelTracked.keySet().iterator();
                while (it.hasNext()) {
                    if (!aliveSubLevels.contains(it.next())) {
                        it.remove();
                    }
                }
            }
        }
    }
}
