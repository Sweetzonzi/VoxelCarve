package io.github.sweetzonzi.voxel_carve.core;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.List;

/**
 * 活塞推动/拉回期间微体素损伤迁移的线程局部上下文与原生 NBT 编解码工具。
 * <p>
 * 采用 {@link ThreadLocal} 帧栈而非静态全局字段，确保整合单人模式下服务端线程与客户端线程并发执行
 * {@code PistonBaseBlock#moveBlocks} 时互不干扰，且支持嵌套/重入推动调用。
 * <p>
 * 持久化使用原生 {@link CompoundTag}（键 {@value #NBT_KEY}），不依赖 NeoForge Attachment 或 Forge Capability，
 * 以便 {@code 1.21.1-neoforge} 与 {@code 1.20.1-forge} 共用同一套极简逻辑。
 */
public final class PistonDamageTransfer {

    /** 存储在 {@code PistonMovingBlockEntity} NBT 中的微体素损伤子标签键。 */
    public static final String NBT_KEY = "voxel_carve_damage";

    private static final class MoveStack {
        int depth = 0;
        @SuppressWarnings("unchecked")
        Long2ObjectOpenHashMap<BlockVoxelDamage>[] slots = new Long2ObjectOpenHashMap[4];

        void push() {
            if (depth >= slots.length) {
                slots = Arrays.copyOf(slots, slots.length << 1);
            }
            slots[depth++] = null;
        }

        void setTop(@Nullable Long2ObjectOpenHashMap<BlockVoxelDamage> map) {
            if (depth > 0) {
                slots[depth - 1] = map;
            }
        }

        @Nullable Long2ObjectOpenHashMap<BlockVoxelDamage> peekTop() {
            return depth > 0 ? slots[depth - 1] : null;
        }

        void pop() {
            if (depth > 0) {
                slots[--depth] = null;
            }
        }
    }

    private static final ThreadLocal<MoveStack> STACK = ThreadLocal.withInitial(MoveStack::new);

    private PistonDamageTransfer() {
    }

    /**
     * 在服务端开始执行一次 {@code PistonBaseBlock#moveBlocks} 前压入新的搬运帧。
     */
    public static void beginMove() {
        STACK.get().push();
    }

    /**
     * 在活塞开始覆写世界方块之前，一次性拍下所有待推动坐标上的微体素损伤快照，
     * 并以推动后的目标坐标 {@code srcPos.relative(moveDir)} 为键存入当前帧。
     *
     * @param level   服务端世界实例
     * @param toPush  即将被活塞推动的源方块坐标列表
     * @param moveDir 本次推动方向（伸出时为活塞朝向，收回时为反方向）
     */
    public static void captureToPush(
        @NotNull ServerLevel level,
        @NotNull List<BlockPos> toPush,
        @NotNull Direction moveDir
    ) {
        if (toPush.isEmpty()) return;
        LevelVoxelDamageManager mgr = LevelVoxelDamageManager.getOrNull(level);
        if (mgr == null || !mgr.hasAnyDamagedBlocks()) return;

        MoveStack stack = STACK.get();
        if (stack.depth <= 0) return;

        Long2ObjectOpenHashMap<BlockVoxelDamage> captured = null;
        for (BlockPos srcPos : toPush) {
            BlockVoxelDamage snap = mgr.snapshotBlockDamage(srcPos);
            if (snap == null) continue;
            if (captured == null) {
                captured = new Long2ObjectOpenHashMap<>();
            }
            captured.put(srcPos.relative(moveDir).asLong(), snap);
        }
        if (captured != null) {
            stack.setTop(captured);
        }
    }

    /**
     * 将当前帧中与目标坐标匹配的受损快照挂载到新创建的 {@code PistonMovingBlockEntity} 上。
     *
     * @param blockEntity 刚刚交给 {@code Level#setBlockEntity} 的方块实体（可为 {@code null}）
     */
    public static void attachCarriedDamage(@Nullable BlockEntity blockEntity) {
        if (blockEntity == null) return;
        MoveStack stack = STACK.get();
        Long2ObjectOpenHashMap<BlockVoxelDamage> map = stack.peekTop();
        if (map == null || map.isEmpty()) return;
        if (blockEntity instanceof PistonDamageCarrier carrier) {
            BlockVoxelDamage carried = map.remove(blockEntity.getBlockPos().asLong());
            if (carried != null) {
                carrier.voxelCarve$setCarriedDamage(carried);
            }
        }
    }

    /**
     * 在一次 {@code PistonBaseBlock#moveBlocks} 返回时弹出当前搬运帧，释放引用。
     */
    public static void endMove() {
        STACK.get().pop();
    }

    /**
     * 将搬运中的 {@link BlockVoxelDamage} 编码写入原生 {@link CompoundTag}。
     *
     * @param tag    目标 NBT 标签
     * @param damage 待序列化的损伤快照（为空或全零时跳过写入）
     */
    public static void writeNbt(@NotNull CompoundTag tag, @Nullable BlockVoxelDamage damage) {
        if (damage == null || damage.isEmpty()) return;
        long[] trimmed = VoxelBitMath.trimTrailingZeros(damage.carvedMask);
        if (trimmed.length == 0) return;

        CompoundTag sub = new CompoundTag();
        sub.putLongArray("m", trimmed);
        if (damage.recoverAtGameTime > 0L) {
            sub.putLong("r", damage.recoverAtGameTime);
        }
        if (damage.scorchLevel > 0) {
            sub.putByte("s", (byte) Math.min(15, damage.scorchLevel));
        }
        tag.put(NBT_KEY, sub);
    }

    /**
     * 从原生 {@link CompoundTag} 解码搬运中的 {@link BlockVoxelDamage}。
     *
     * @param tag 来源 NBT 标签
     * @return 解码后的损伤快照；不含有效数据时返回 {@code null}
     */
    public static @Nullable BlockVoxelDamage readNbt(@NotNull CompoundTag tag) {
        if (!tag.contains(NBT_KEY, Tag.TAG_COMPOUND)) return null;
        CompoundTag sub = tag.getCompound(NBT_KEY);
        long[] trimmed = sub.getLongArray("m");
        if (trimmed.length == 0) return null;

        long[] full = VoxelBitMath.expandToFull(trimmed);
        int bits = VoxelBitMath.countBits(full);
        if (bits <= 0) return null;

        long recoverAt = sub.getLong("r");
        int scorch = sub.getByte("s") & 0xFF;
        return new BlockVoxelDamage(full, bits, 1, recoverAt, VoxelHalfCollision.UNCHANGED, scorch);
    }
}
