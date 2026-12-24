package io.github.sweetzonzi.voxel_carve.core;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.level.ChunkWatchEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.tick.LevelTickEvent;

/**
 * 地形微体素破坏的公共生命周期事件监听（跨线程收集器排空 / 区块加载与同步 / 自动恢复 / 刷包）。
 */
public final class TerrainVoxelDamageEvents {

    private TerrainVoxelDamageEvents() {
    }

    @SubscribeEvent(priority = EventPriority.HIGH)
    public static void onLevelTickPre(LevelTickEvent.Pre event) {
        if (!(event.getLevel() instanceof ServerLevel level)) return;
        LevelVoxelDamageManager mgr = LevelVoxelDamageManager.getOrNull(level);
        if (mgr != null) {
            mgr.drainAsyncQueue();
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onLevelTickPost(LevelTickEvent.Post event) {
        if (!(event.getLevel() instanceof ServerLevel level)) return;
        LevelVoxelDamageManager mgr = LevelVoxelDamageManager.getOrNull(level);
        if (mgr == null) return;
        mgr.drainAsyncQueue();
        mgr.tickRecovery();
        mgr.flushClientUpdates();
    }

    @SubscribeEvent
    public static void onChunkWatchSent(ChunkWatchEvent.Sent event) {
        ServerLevel level = event.getLevel();
        LevelVoxelDamageManager mgr = LevelVoxelDamageManager.getOrNull(level);
        if (mgr == null) mgr = LevelVoxelDamageManager.get(level);
        mgr.sendChunkToPlayer(event.getChunk(), event.getPlayer());
    }

    @SubscribeEvent
    public static void onChunkLoad(ChunkEvent.Load event) {
        if (!(event.getLevel() instanceof ServerLevel level)) return;
        if (!(event.getChunk() instanceof LevelChunk chunk)) return;
        LevelVoxelDamageManager.get(level).onChunkLoaded(chunk);
    }

    @SubscribeEvent
    public static void onChunkUnload(ChunkEvent.Unload event) {
        if (!(event.getLevel() instanceof ServerLevel level)) return;
        if (!(event.getChunk() instanceof LevelChunk chunk)) return;
        LevelVoxelDamageManager mgr = LevelVoxelDamageManager.getOrNull(level);
        if (mgr != null) mgr.onChunkUnloaded(chunk);
    }

    @SubscribeEvent
    public static void onLevelUnload(LevelEvent.Unload event) {
        if (!(event.getLevel() instanceof ServerLevel level)) return;
        LevelVoxelDamageManager.remove(level);
    }
}
