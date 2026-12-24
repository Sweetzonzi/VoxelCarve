package io.github.sweetzonzi.voxel_carve.core;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.LongStream;

/**
 * 挂在 {@code LevelChunk} 上的稀疏微体素损伤 Attachment 数据。
 * <p>
 * 线程安全契约：本对象仅在服务端主线程读写（反序列化阶段由区块 IO 线程通过 {@link #CODEC} 构造，
 * 并在 {@link LevelVoxelDamageManager#onChunkLoaded} 接管至主线程后才投入使用）。
 * <p>
 * 关键不变量：
 * <ul>
 *     <li>{@link #entries} 以 {@code BlockPos.asLong()} 为键，仅存放仍存在微体素空洞的受损方块；</li>
 *     <li>{@link #earliestRecoverAt} 为内存瞬态缓存，维护 {@link #entries} 中所有正值
 *         {@link BlockVoxelDamage#recoverAtGameTime} 的最小值（无待恢复方块时为 {@link Long#MAX_VALUE}），
 *         供恢复调度器做 O(1) 区块级快跳过。</li>
 * </ul>
 */
public final class ChunkVoxelDamage {

    /** 本区块内的受损方块稀疏映射表（键为 {@code BlockPos.asLong()}）。 */
    public final Long2ObjectOpenHashMap<BlockVoxelDamage> entries;

    /**
     * 本区块内所有待恢复方块中最早的到期世界时刻（内存瞬态缓存，不随 NBT 持久化）。
     * <p>
     * 若区块内无待恢复条目则为 {@link Long#MAX_VALUE}；任何可能抬升或移除最小到期时刻的变更
     * 均须调用 {@link #recomputeEarliestRecoverAt()} 重新校准。
     */
    public transient long earliestRecoverAt = Long.MAX_VALUE;

    /**
     * 构造一份空的区块微体素损伤数据。
     */
    public ChunkVoxelDamage() {
        this(new Long2ObjectOpenHashMap<>());
    }

    /**
     * 使用已有受损方块映射表构造区块微体素损伤数据。
     * <p>
     * 构造后 {@link #earliestRecoverAt} 默认为 {@link Long#MAX_VALUE}；若 {@code entries} 非空，
     * 调用方应在纳入恢复调度前调用 {@link #recomputeEarliestRecoverAt()} 校准缓存。
     *
     * @param entries 受损方块稀疏映射表
     */
    public ChunkVoxelDamage(Long2ObjectOpenHashMap<BlockVoxelDamage> entries) {
        this.entries = entries;
    }

    /**
     * 判断本区块是否不包含任何受损方块记录。
     *
     * @return 若 {@link #entries} 为空则返回 {@code true}
     */
    public boolean isEmpty() {
        return entries.isEmpty();
    }

    /**
     * 记录单个方块的新恢复到期时刻，仅当该时刻为正且早于当前 {@link #earliestRecoverAt} 时向前收紧缓存（O(1)）。
     * <p>
     * 若某个原先持有最小到期时刻的方块被延后或移除，请改用 {@link #recomputeEarliestRecoverAt()} 重算。
     *
     * @param recoverAtGameTime 目标恢复到期世界时刻（{@code <= 0} 表示未排期，将被忽略）
     */
    public void noteRecoverAt(long recoverAtGameTime) {
        if (recoverAtGameTime > 0L && recoverAtGameTime < earliestRecoverAt) {
            earliestRecoverAt = recoverAtGameTime;
        }
    }

    /**
     * 扫描 {@link #entries} 中全部条目，重算最小正值 {@link BlockVoxelDamage#recoverAtGameTime}
     * 并回写至 {@link #earliestRecoverAt}。
     *
     * @return 最早到期世界时刻；若无任何待恢复条目则返回 {@link Long#MAX_VALUE}
     */
    public long recomputeEarliestRecoverAt() {
        long min = Long.MAX_VALUE;
        for (BlockVoxelDamage dmg : entries.values()) {
            long recoverAt = dmg.recoverAtGameTime;
            if (recoverAt > 0L && recoverAt < min) {
                min = recoverAt;
            }
        }
        earliestRecoverAt = min;
        return min;
    }

    private record SerializedEntry(long posKey, long[] carvedMask, long recoverAtGameTime, int scorchLevel) {
    }

    private static final Codec<SerializedEntry> ENTRY_CODEC = RecordCodecBuilder.create(instance -> instance.group(
        Codec.LONG.fieldOf("p").forGetter(SerializedEntry::posKey),
        Codec.LONG_STREAM.fieldOf("m").forGetter(e -> LongStream.of(e.carvedMask)),
        Codec.LONG.optionalFieldOf("r", 0L).forGetter(SerializedEntry::recoverAtGameTime),
        Codec.INT.optionalFieldOf("s", 0).forGetter(SerializedEntry::scorchLevel)
    ).apply(instance, (pos, stream, recoverAt, scorch) ->
        new SerializedEntry(pos, stream.toArray(), recoverAt, Math.max(0, Math.min(15, scorch)))
    ));

    /**
     * 区块微体素损伤 Attachment 的持久化编解码器（仅序列化非空位图、恢复时间戳与焦黑等级；
     * 瞬态缓存 {@link #earliestRecoverAt} 与半格碰撞缓存不入盘，由加载阶段重建）。
     */
    public static final Codec<ChunkVoxelDamage> CODEC = ENTRY_CODEC.listOf().xmap(
        list -> {
            Long2ObjectOpenHashMap<BlockVoxelDamage> map = new Long2ObjectOpenHashMap<>(list.size());
            for (SerializedEntry e : list) {
                if (e.carvedMask.length == 0) continue;
                long[] fullMask = VoxelBitMath.expandToFull(e.carvedMask);
                BlockVoxelDamage dmg = new BlockVoxelDamage(
                    fullMask,
                    VoxelBitMath.countBits(fullMask),
                    1,
                    e.recoverAtGameTime,
                    VoxelHalfCollision.UNCHANGED,
                    e.scorchLevel
                );
                map.put(e.posKey, dmg);
            }
            return new ChunkVoxelDamage(map);
        },
        chunkData -> {
            List<SerializedEntry> list = new ArrayList<>(chunkData.entries.size());
            ObjectIterator<Long2ObjectMap.Entry<BlockVoxelDamage>> it = chunkData.entries.long2ObjectEntrySet().fastIterator();
            while (it.hasNext()) {
                Long2ObjectMap.Entry<BlockVoxelDamage> entry = it.next();
                long[] trimmed = VoxelBitMath.trimTrailingZeros(entry.getValue().carvedMask);
                if (trimmed.length > 0) {
                    list.add(new SerializedEntry(
                        entry.getLongKey(),
                        trimmed,
                        entry.getValue().recoverAtGameTime,
                        entry.getValue().scorchLevel
                    ));
                }
            }
            return list;
        }
    );
}
