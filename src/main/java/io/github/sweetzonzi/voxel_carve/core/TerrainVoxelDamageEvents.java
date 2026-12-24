package io.github.sweetzonzi.voxel_carve.core;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.ChunkDataEvent;
import net.minecraftforge.event.level.ChunkEvent;
import net.minecraftforge.event.level.ChunkWatchEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;

/**
 * 地形微体素破坏的公共生命周期事件监听（跨线程收集器排空 / 区块 NBT 持久化 / 加载同步 / 自动恢复 / 刷包）。
 */
public final class TerrainVoxelDamageEvents {

    private TerrainVoxelDamageEvents() {
    }

    @SubscribeEvent(priority = EventPriority.HIGH)
    public static void onLevelTickStart(TickEvent.LevelTickEvent event) {
        if (event.phase != TickEvent.Phase.START) return;
        if (!(event.level instanceof ServerLevel level)) return;
        LevelVoxelDamageManager mgr = LevelVoxelDamageManager.getOrNull(level);
        if (mgr != null) {
            mgr.drainAsyncQueue();
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onLevelTickEnd(TickEvent.LevelTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        if (!(event.level instanceof ServerLevel level)) return;
        LevelVoxelDamageManager mgr = LevelVoxelDamageManager.getOrNull(level);
        if (mgr == null) return;
        mgr.drainAsyncQueue();
        mgr.tickRecovery();
        mgr.flushClientUpdates();
    }

    @SubscribeEvent
    public static void onChunkWatch(ChunkWatchEvent.Watch event) {
        ServerLevel level = event.getLevel();
        LevelVoxelDamageManager mgr = LevelVoxelDamageManager.getOrNull(level);
        if (mgr == null) mgr = LevelVoxelDamageManager.get(level);
        mgr.sendChunkToPlayer(event.getChunk(), event.getPlayer());
    }

    @SubscribeEvent
    public static void onChunkDataLoad(ChunkDataEvent.Load event) {
        if (!(event.getLevel() instanceof ServerLevel level)) return;
        LevelVoxelDamageManager.get(level).onChunkDataLoad(event.getChunk().getPos(), event.getData());
    }

    @SubscribeEvent
    public static void onChunkDataSave(ChunkDataEvent.Save event) {
        if (!(event.getLevel() instanceof ServerLevel level)) return;
        LevelVoxelDamageManager mgr = LevelVoxelDamageManager.getOrNull(level);
        if (mgr != null) {
            mgr.onChunkDataSave(event.getChunk().getPos(), event.getData());
        }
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
