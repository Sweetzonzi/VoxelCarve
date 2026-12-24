package io.github.sweetzonzi.voxel_carve.api.async;

import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * 可选的工作线程本地微体素叠加缓存（<b>单工作线程独占访问，非线程安全，零锁</b>）。
 * <p>
 * 适用于拥有独立步进线程的调用方（如物理引擎线程、异步投射物求解线程）：
 * <ul>
 *     <li>{@code syncedMainHoles}：上一同步窗口从主线程拷贝的 Section 权威空洞掩码；</li>
 *     <li>{@code pendingLocalHoles}：本工作步内本线程已经算完但尚未被主线程合入的新挖掩码（OR 叠加），
 *         保证同一步内后续射线/连发能立即看到刚刚挖出的洞（Read-Your-Own-Writes）；</li>
 *     <li>在同步窗口（工作线程暂停/IDLE 间隙）调用 {@link #replaceSectionSyncedHoles(long, Int2ObjectOpenHashMap)} 时，
 *         自动刷入最新主线程掩码并清掉该 Section 的旧 pending 叠加。</li>
 * </ul>
 * <p>
 * <b>线程安全契约：</b>内部基于 fastutil 非并发哈希表，<b>严禁</b>主线程与工作线程并发读写同一实例；
 * {@link #replaceSectionSyncedHoles} 与 {@link #clear} 只能在工作线程停步同步窗口或工作线程自身调用。
 * 调用方也可选择完全自行维护缓存（例如直接挂载到自有地形 Section 结构中），不必强制使用本类。
 *
 * <h2>使用示例</h2>
 * <pre>{@code
 * // 1) 同步窗口（工作线程 IDLE）：将主线程最新快照灌入叠加缓存
 * Int2ObjectOpenHashMap<long[]> synced = VoxelCarveCollector.copySectionHoleMasks(serverLevel, sectionPos);
 * overlay.replaceSectionSyncedHoles(sectionPos.asLong(), synced);
 *
 * // 2) 工作线程内：读取合并视图并写入新挖增量
 * long[] delta = VoxelMath.computeSphereDelta(
 *     pos, solidMask,
 *     overlay.getSyncedHoles(pos.getX(), pos.getY(), pos.getZ()),
 *     overlay.getPendingHoles(pos.getX(), pos.getY(), pos.getZ()),
 *     center, radius, profile
 * );
 * if (delta != null) {
 *     overlay.accumulatePending(pos, delta);
 *     VoxelCarveCollector.enqueueBlockDelta(serverLevel, pos, state, delta, profile.quantizedScorch(), opMeta);
 * }
 * }</pre>
 */
public final class ThreadVoxelOverlay {

    private final Long2ObjectOpenHashMap<Int2ObjectOpenHashMap<long[]>> syncedBySection = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<Int2ObjectOpenHashMap<long[]>> pendingBySection = new Long2ObjectOpenHashMap<>();

    /**
     * 在同步窗口替换指定 Section 的权威空洞快照，并自动清空该 Section 的本地 pending 叠加。
     * <p>
     * <b>线程安全：</b>仅在工作线程暂停的同步窗口（或由持有该缓存的单一工作线程自身）调用。
     *
     * @param sectionLong Section 编码键（来自 {@link SectionPos#asLong()}）
     * @param syncedMasks 主线程拷贝的 {@code localIdx -> long[64]} 掩码表（由
     *                    {@link VoxelCarveCollector#copySectionHoleMasks} 返回）；为 {@code null} 或空时移除该 Section 记录
     */
    public void replaceSectionSyncedHoles(long sectionLong, @Nullable Int2ObjectOpenHashMap<long[]> syncedMasks) {
        if (syncedMasks == null || syncedMasks.isEmpty()) {
            syncedBySection.remove(sectionLong);
        } else {
            syncedBySection.put(sectionLong, syncedMasks);
        }
        pendingBySection.remove(sectionLong);
    }

    /**
     * 清空全部已同步与待合入缓存（维度卸载或重置时在同步窗口调用）。
     */
    public void clear() {
        syncedBySection.clear();
        pendingBySection.clear();
    }

    /**
     * 获取指定方块来自主线程快照的权威空洞掩码（单工作线程调用）。
     *
     * @param bx 方块世界 X 坐标
     * @param by 方块世界 Y 坐标
     * @param bz 方块世界 Z 坐标
     * @return {@code long[64]} 空洞位图（请勿原地修改）；无记录时返回 {@code null}
     */
    public @Nullable long[] getSyncedHoles(int bx, int by, int bz) {
        Int2ObjectOpenHashMap<long[]> sec = syncedBySection.get(SectionPos.asLong(bx >> 4, by >> 4, bz >> 4));
        if (sec == null) return null;
        return sec.get(VoxelBitMath.sectionLocalIndex(bx & 15, by & 15, bz & 15));
    }

    /**
     * 获取指定方块在本步工作线程中已累计但尚未合入主线程的本地空洞掩码（单工作线程调用）。
     *
     * @param bx 方块世界 X 坐标
     * @param by 方块世界 Y 坐标
     * @param bz 方块世界 Z 坐标
     * @return {@code long[64]} 本地空洞位图（请勿在外部直接修改）；无记录时返回 {@code null}
     */
    public @Nullable long[] getPendingHoles(int bx, int by, int bz) {
        Int2ObjectOpenHashMap<long[]> sec = pendingBySection.get(SectionPos.asLong(bx >> 4, by >> 4, bz >> 4));
        if (sec == null) return null;
        return sec.get(VoxelBitMath.sectionLocalIndex(bx & 15, by & 15, bz & 15));
    }

    /**
     * 判断指定方块在主线程快照或本地叠加缓存中是否存在任何空洞记录（单工作线程调用）。
     *
     * @param bx 方块世界 X 坐标
     * @param by 方块世界 Y 坐标
     * @param bz 方块世界 Z 坐标
     * @return {@code true} 表示至少一层存在空洞记录；否则返回 {@code false}
     */
    public boolean hasHoleDamage(int bx, int by, int bz) {
        long secLong = SectionPos.asLong(bx >> 4, by >> 4, bz >> 4);
        int localIdx = VoxelBitMath.sectionLocalIndex(bx & 15, by & 15, bz & 15);
        Int2ObjectOpenHashMap<long[]> synced = syncedBySection.get(secLong);
        if (synced != null && synced.containsKey(localIdx)) return true;
        Int2ObjectOpenHashMap<long[]> pending = pendingBySection.get(secLong);
        return pending != null && pending.containsKey(localIdx);
    }

    /**
     * 判断方块 {@code (bx, by, bz)} 内指定微体素在 {@code synced | pending} 并集视图下是否已被挖空（单工作线程调用）。
     *
     * @param bx              方块世界 X 坐标
     * @param by              方块世界 Y 坐标
     * @param bz              方块世界 Z 坐标
     * @param voxelLocalIndex 块内微体素线性索引 {@code lx + (ly << 4) + (lz << 8)}（范围 {@code 0..4095}）
     * @return {@code true} 表示该微体素已被挖空；否则返回 {@code false}
     */
    public boolean isHoleBitSet(int bx, int by, int bz, int voxelLocalIndex) {
        long secLong = SectionPos.asLong(bx >> 4, by >> 4, bz >> 4);
        int blockLocalIdx = VoxelBitMath.sectionLocalIndex(bx & 15, by & 15, bz & 15);
        Int2ObjectOpenHashMap<long[]> synced = syncedBySection.get(secLong);
        if (synced != null) {
            long[] m = synced.get(blockLocalIdx);
            if (m != null && VoxelBitMath.isBitSet(m, voxelLocalIndex)) return true;
        }
        Int2ObjectOpenHashMap<long[]> pending = pendingBySection.get(secLong);
        if (pending != null) {
            long[] p = pending.get(blockLocalIdx);
            if (p != null && VoxelBitMath.isBitSet(p, voxelLocalIndex)) return true;
        }
        return false;
    }

    /**
     * 将本工作线程刚算出的 {@code deltaMask} 按位 OR 合并进本地 pending 叠加缓存（单工作线程调用）。
     * <p>
     * 首次写入时会自动拷贝 {@code deltaMask}，后续写入按位 OR 合入，因此调用方仍可将原 {@code deltaMask}
     * 安全投递给 {@link VoxelCarveCollector#enqueueBlockDelta}。
     *
     * @param pos       目标方块世界坐标（不可为 {@code null}）
     * @param deltaMask 本次新挖的 {@code long[64]} 增量掩码（不可为 {@code null}）
     */
    public void accumulatePending(@NotNull BlockPos pos, long @NotNull [] deltaMask) {
        accumulatePending(pos.getX(), pos.getY(), pos.getZ(), deltaMask);
    }

    /**
     * 将本工作线程刚算出的 {@code deltaMask} 按位 OR 合并进本地 pending 叠加缓存（单工作线程调用）。
     *
     * @param bx        方块世界 X 坐标
     * @param by        方块世界 Y 坐标
     * @param bz        方块世界 Z 坐标
     * @param deltaMask 本次新挖的 {@code long[64]} 增量掩码（不可为 {@code null}）
     */
    public void accumulatePending(int bx, int by, int bz, long @NotNull [] deltaMask) {
        long secLong = SectionPos.asLong(bx >> 4, by >> 4, bz >> 4);
        int localIdx = VoxelBitMath.sectionLocalIndex(bx & 15, by & 15, bz & 15);
        Int2ObjectOpenHashMap<long[]> sec = pendingBySection.get(secLong);
        if (sec == null) {
            sec = new Int2ObjectOpenHashMap<>(4);
            pendingBySection.put(secLong, sec);
        }
        long[] existing = sec.get(localIdx);
        if (existing == null) {
            sec.put(localIdx, deltaMask.clone());
        } else {
            int limit = Math.min(existing.length, deltaMask.length);
            for (int w = 0; w < limit; w++) {
                existing[w] |= deltaMask[w];
            }
        }
    }
}
