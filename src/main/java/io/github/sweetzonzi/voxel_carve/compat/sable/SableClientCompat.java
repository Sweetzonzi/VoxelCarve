package io.github.sweetzonzi.voxel_carve.compat.sable;

import dev.ryanhcode.sable.api.sublevel.ClientSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.sublevel.ClientSubLevel;
import dev.ryanhcode.sable.sublevel.SubLevel;
import dev.ryanhcode.sable.sublevel.plot.PlotChunkHolder;
import io.github.sweetzonzi.voxel_carve.VoxelCarve;
import io.github.sweetzonzi.voxel_carve.api.TerrainVoxelDamage;
import io.github.sweetzonzi.voxel_carve.api.VoxelSpaceProvider;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.LevelEvent;
import org.jetbrains.annotations.NotNull;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Sable（1.21.1）客户端可选兼容桥：
 * <ol>
 *     <li>向 {@link SableSpaceProvider} 注入基于 {@link ClientSubLevel#renderPose()}（无参当帧渲染缓存）的零 GC 位姿读取器，
 *         避免带参 {@code renderPose(float)} 污染 Sable 缓存或在 {@code /tick freeze} 下与深度缓冲错位；</li>
 *     <li>监测客户端子世界离场与区块卸载，调用 {@link TerrainVoxelDamage#clearClientChunk} 及时释放微体素、焦痕、半格碰撞与红热缓存。</li>
 * </ol>
 */
final class SableClientCompat {

    private static boolean initialized = false;
    private static final Map<UUID, Set<ChunkPos>> KNOWN_CLIENT_CHUNKS = new HashMap<>();

    private SableClientCompat() {
    }

    static synchronized void init() {
        if (initialized) return;
        initialized = true;
        SableSpaceProvider.setClientPoseReader(SableClientCompat::readClientRenderPose);
        NeoForge.EVENT_BUS.register(SableClientCompat.class);
    }

    private static boolean readClientRenderPose(
        @NotNull Level level,
        @NotNull UUID subLevelId,
        @NotNull VoxelSpaceProvider.RenderPose out
    ) {
        if (!(level instanceof ClientLevel clientLevel)) return false;
        ClientSubLevelContainer container = SubLevelContainer.getContainer(clientLevel);
        if (container == null) return false;
        SubLevel raw = container.getSubLevel(subLevelId);
        if (!(raw instanceof ClientSubLevel clientSubLevel)
            || clientSubLevel.isRemoved()
            || clientSubLevel.getLevel() != clientLevel) {
            return false;
        }
        // 使用无参 renderPose()：与 Sable 全部渲染分发器保持完全同源位姿，且不覆写 Sable 内部缓存
        SableSpaceProvider.copyPose3dcToRenderPose(clientSubLevel.renderPose(), out);
        return true;
    }

    @SubscribeEvent
    public static void onClientTickPost(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel clientLevel = mc != null ? mc.level : null;
        if (clientLevel == null) {
            KNOWN_CLIENT_CHUNKS.clear();
            return;
        }
        try {
            syncClientSubLevelChunks(clientLevel);
        } catch (Throwable t) {
            VoxelCarve.LOGGER.debug("Sable client chunk cleanup skipped due to error: {}", t.getMessage());
        }
    }

    @SubscribeEvent
    public static void onLevelUnload(LevelEvent.Unload event) {
        if (!event.getLevel().isClientSide()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.level != null && event.getLevel() != mc.level) return;
        KNOWN_CLIENT_CHUNKS.clear();
    }

    private static void syncClientSubLevelChunks(@NotNull ClientLevel clientLevel) {
        ClientSubLevelContainer container = SubLevelContainer.getContainer(clientLevel);
        if (container == null) return;

        Set<UUID> aliveSubLevels = null;
        for (ClientSubLevel subLevel : container.getAllSubLevels()) {
            if (subLevel.isRemoved() || subLevel.getLevel() != clientLevel) continue;
            UUID subId = subLevel.getUniqueId();
            if (aliveSubLevels == null) aliveSubLevels = new HashSet<>();
            aliveSubLevels.add(subId);

            Set<ChunkPos> currentChunks = new HashSet<>();
            for (PlotChunkHolder holder : subLevel.getPlot().getLoadedChunks()) {
                if (holder.getChunk() != null) {
                    currentChunks.add(holder.getChunk().getPos());
                }
            }
            Set<ChunkPos> prevChunks = KNOWN_CLIENT_CHUNKS.put(subId, currentChunks);
            if (prevChunks != null) {
                for (ChunkPos oldPos : prevChunks) {
                    if (!currentChunks.contains(oldPos)) {
                        TerrainVoxelDamage.clearClientChunk(clientLevel, oldPos);
                    }
                }
            }
        }

        if (!KNOWN_CLIENT_CHUNKS.isEmpty()) {
            Iterator<Map.Entry<UUID, Set<ChunkPos>>> it = KNOWN_CLIENT_CHUNKS.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<UUID, Set<ChunkPos>> entry = it.next();
                if (aliveSubLevels == null || !aliveSubLevels.contains(entry.getKey())) {
                    for (ChunkPos oldPos : entry.getValue()) {
                        TerrainVoxelDamage.clearClientChunk(clientLevel, oldPos);
                    }
                    it.remove();
                }
            }
        }
    }
}
