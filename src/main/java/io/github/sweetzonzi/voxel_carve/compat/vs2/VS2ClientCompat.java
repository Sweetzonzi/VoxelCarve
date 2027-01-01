package io.github.sweetzonzi.voxel_carve.compat.vs2;

import io.github.sweetzonzi.voxel_carve.VoxelCarve;
import io.github.sweetzonzi.voxel_carve.api.TerrainVoxelDamage;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.LevelEvent;
import org.valkyrienskies.core.api.events.ShipUnloadEventClient;
import org.valkyrienskies.core.api.ships.ClientShip;
import org.valkyrienskies.core.api.world.ClientShipWorld;
import org.valkyrienskies.mod.api.ValkyrienSkies;

import java.util.function.Consumer;

/**
 * Valkyrien Skies 2 客户端船厂区块卸载清理适配（仅限客户端加载）。
 * <p>
 * VS2 的 {@code MixinClientChunkCache} 会拦截船厂区块卸载并取消原版 {@code ClientChunkCache#drop}，
 * 不会触发 Forge {@code ChunkEvent.Unload}。本类同时监听 VS2 {@link ShipUnloadEventClient}
 * 与客户端主线程每 tick 的轻量船体区块差集，确保船体离场或单个船厂区块被移除时立即通过
 * {@link TerrainVoxelDamage#clearClientChunk} 回收客户端损伤快照、表面焦痕与红热条目。
 */
final class VS2ClientCompat {

    private static boolean initialized = false;
    private static ClientLevel trackedLevel = null;
    private static final Long2ObjectOpenHashMap<LongOpenHashSet> TRACKED_SHIP_CHUNKS = new Long2ObjectOpenHashMap<>();
    private static final LongOpenHashSet ACTIVE_SHIP_IDS_SCRATCH = new LongOpenHashSet();
    private static final LongOpenHashSet LIVE_CHUNKS_SCRATCH = new LongOpenHashSet();
    private static final LongArrayList TO_REMOVE_SCRATCH = new LongArrayList();

    private VS2ClientCompat() {
    }

    static void init() {
        if (initialized) return;
        initialized = true;

        ValkyrienSkies.api().getShipUnloadEventClient().on((Consumer<ShipUnloadEventClient>) VS2ClientCompat::onShipUnloadClient);
        MinecraftForge.EVENT_BUS.addListener(VS2ClientCompat::onClientTickEnd);
        MinecraftForge.EVENT_BUS.addListener(VS2ClientCompat::onClientLevelUnload);
    }

    private static void onShipUnloadClient(ShipUnloadEventClient event) {
        ClientShip ship = event.getShip();
        if (ship == null) return;
        long shipId = ship.getId();
        LongArrayList chunks = new LongArrayList();
        ship.getActiveChunksSet().forEach((cx, cz) -> chunks.add(ChunkPos.asLong(cx, cz)));

        Minecraft mc = Minecraft.getInstance();
        if (mc == null) return;
        Runnable cleanup = () -> {
            ClientLevel level = mc.level;
            LongOpenHashSet prev = TRACKED_SHIP_CHUNKS.remove(shipId);
            if (level == null) return;
            for (int i = 0; i < chunks.size(); i++) {
                long ck = chunks.getLong(i);
                TerrainVoxelDamage.clearClientChunk(level, new ChunkPos(ck));
                if (prev != null) prev.remove(ck);
            }
            if (prev != null && !prev.isEmpty()) {
                LongIterator it = prev.iterator();
                while (it.hasNext()) {
                    TerrainVoxelDamage.clearClientChunk(level, new ChunkPos(it.nextLong()));
                }
            }
        };
        if (mc.isSameThread()) {
            cleanup.run();
        } else {
            mc.execute(cleanup);
        }
    }

    private static void onClientTickEnd(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) return;
        ClientLevel level = mc.level;
        if (level == null) {
            trackedLevel = null;
            TRACKED_SHIP_CHUNKS.clear();
            return;
        }
        if (trackedLevel != level) {
            trackedLevel = level;
            TRACKED_SHIP_CHUNKS.clear();
        }

        try {
            ClientShipWorld shipWorld = ValkyrienSkies.getShipWorld(mc);
            if (shipWorld == null) return;
            String dimId = ValkyrienSkies.getDimensionId(level);
            if (dimId == null) return;

            ACTIVE_SHIP_IDS_SCRATCH.clear();
            for (ClientShip ship : shipWorld.getLoadedShips().getIdToShipData().values()) {
                if (ship == null || !dimId.equals(ship.getChunkClaimDimension())) continue;
                long shipId = ship.getId();
                ACTIVE_SHIP_IDS_SCRATCH.add(shipId);

                LongOpenHashSet prevChunks = TRACKED_SHIP_CHUNKS.get(shipId);
                if (prevChunks == null) {
                    prevChunks = new LongOpenHashSet();
                    TRACKED_SHIP_CHUNKS.put(shipId, prevChunks);
                    LongOpenHashSet target = prevChunks;
                    ship.getActiveChunksSet().forEach((cx, cz) -> target.add(ChunkPos.asLong(cx, cz)));
                    continue;
                }

                LIVE_CHUNKS_SCRATCH.clear();
                ship.getActiveChunksSet().forEach((cx, cz) -> LIVE_CHUNKS_SCRATCH.add(ChunkPos.asLong(cx, cz)));

                // 清理从活跃集合中移除或已被 VS2 单独丢弃的船厂区块
                TO_REMOVE_SCRATCH.clear();
                LongIterator prevIt = prevChunks.iterator();
                while (prevIt.hasNext()) {
                    long ck = prevIt.nextLong();
                    if (!LIVE_CHUNKS_SCRATCH.contains(ck)) {
                        TO_REMOVE_SCRATCH.add(ck);
                    }
                }
                for (int i = 0; i < TO_REMOVE_SCRATCH.size(); i++) {
                    long ck = TO_REMOVE_SCRATCH.getLong(i);
                    prevChunks.remove(ck);
                    TerrainVoxelDamage.clearClientChunk(level, new ChunkPos(ck));
                }

                LongIterator liveIt = LIVE_CHUNKS_SCRATCH.iterator();
                while (liveIt.hasNext()) {
                    prevChunks.add(liveIt.nextLong());
                }
            }

            if (!TRACKED_SHIP_CHUNKS.isEmpty()) {
                ObjectIterator<Long2ObjectMap.Entry<LongOpenHashSet>> it =
                    TRACKED_SHIP_CHUNKS.long2ObjectEntrySet().fastIterator();
                while (it.hasNext()) {
                    Long2ObjectMap.Entry<LongOpenHashSet> entry = it.next();
                    if (ACTIVE_SHIP_IDS_SCRATCH.contains(entry.getLongKey())) continue;
                    LongOpenHashSet oldChunks = entry.getValue();
                    if (oldChunks != null) {
                        LongIterator cIt = oldChunks.iterator();
                        while (cIt.hasNext()) {
                            TerrainVoxelDamage.clearClientChunk(level, new ChunkPos(cIt.nextLong()));
                        }
                    }
                    it.remove();
                }
            }
        } catch (RuntimeException | LinkageError e) {
            VoxelCarve.LOGGER.debug("VS2ClientCompat tick check failed: {}", e.getMessage());
        }
    }

    private static void onClientLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() == trackedLevel) {
            trackedLevel = null;
            TRACKED_SHIP_CHUNKS.clear();
        }
    }
}
