package io.github.sweetzonzi.voxel_carve.compat.sable;

import dev.ryanhcode.sable.api.SubLevelAssemblyHelper;
import io.github.sweetzonzi.voxel_carve.core.BlockVoxelDamage;
import io.github.sweetzonzi.voxel_carve.core.LevelVoxelDamageManager;
import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelHalfCollision;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Rotation;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Sable 子世界装配、断裂分裂与拆卸搬迁期间的微体素损伤同步迁移器。
 * <p>
 * 配合 {@code SableSubLevelAssemblyMixin} 在 {@link SubLevelAssemblyHelper#moveBlocks} 前后工作：
 * <ul>
 *     <li>搬迁前在源世界抓取受影响坐标的 {@link BlockVoxelDamage} 快照，并按 {@link Rotation} 旋转块内 {@code 16³} 掩码；</li>
 *     <li>搬迁后清理源坐标残留的幽灵损伤（{@code moveBlocks} 直接写区块，绕过原版方块变更回调），
 *         并在目标世界新坐标还原空洞掩码、焦黑等级、半格碰撞与恢复时钟。</li>
 * </ul>
 * <p>
 * 采用每线程嵌套帧栈，零损快路径在源世界无受损方块时零堆分配。
 */
public final class SableMoveDamageTransfer {

    private record MovedEntry(BlockPos srcPos, BlockPos dstPos, BlockVoxelDamage damage) {
    }

    private static final class MoveStack {
        int depth = 0;
        @SuppressWarnings("unchecked")
        List<MovedEntry>[] slots = new List[4];

        void push(@Nullable List<MovedEntry> entries) {
            if (depth >= slots.length) {
                slots = Arrays.copyOf(slots, slots.length << 1);
            }
            slots[depth++] = entries;
        }

        @Nullable List<MovedEntry> pop() {
            if (depth <= 0) return null;
            List<MovedEntry> top = slots[--depth];
            slots[depth] = null;
            return top;
        }
    }

    private static final ThreadLocal<MoveStack> STACK = ThreadLocal.withInitial(MoveStack::new);

    private SableMoveDamageTransfer() {
    }

    /**
     * 在 {@link SubLevelAssemblyHelper#moveBlocks} 入口抓取所有待搬迁方块的微体素损伤快照。
     *
     * @param sourceLevel 源服务端世界
     * @param transform   Sable 装配/分裂/拆卸变换
     * @param positions   待搬迁的源方块坐标集合
     */
    public static void beginMove(
        @NotNull ServerLevel sourceLevel,
        @NotNull SubLevelAssemblyHelper.AssemblyTransform transform,
        @NotNull Iterable<BlockPos> positions
    ) {
        LevelVoxelDamageManager srcMgr = LevelVoxelDamageManager.getOrNull(sourceLevel);
        if (srcMgr == null || !srcMgr.hasAnyDamagedBlocks()) {
            STACK.get().push(null);
            return;
        }

        Rotation rotation = transform.getRotation();
        List<MovedEntry> captured = null;
        for (BlockPos rawSrc : positions) {
            BlockVoxelDamage snap = srcMgr.snapshotBlockDamage(rawSrc);
            if (snap == null) continue;
            BlockVoxelDamage oriented = rotateDamageY(snap, rotation);
            if (captured == null) {
                captured = new ArrayList<>();
            }
            captured.add(new MovedEntry(rawSrc.immutable(), transform.apply(rawSrc).immutable(), oriented));
        }
        STACK.get().push(captured);
    }

    /**
     * 在 {@link SubLevelAssemblyHelper#moveBlocks} 返回时清理源坐标幽灵损伤并在目标坐标还原微体素损伤。
     *
     * @param sourceLevel 源服务端世界
     * @param transform   Sable 装配/分裂/拆卸变换
     */
    public static void endMove(
        @NotNull ServerLevel sourceLevel,
        @NotNull SubLevelAssemblyHelper.AssemblyTransform transform
    ) {
        List<MovedEntry> entries = STACK.get().pop();
        if (entries == null || entries.isEmpty()) return;

        LevelVoxelDamageManager srcMgr = LevelVoxelDamageManager.getOrNull(sourceLevel);
        if (srcMgr != null) {
            for (MovedEntry entry : entries) {
                srcMgr.clearBlock(entry.srcPos());
            }
        }

        ServerLevel dstLevel = transform.getLevel();
        if (dstLevel == null) return;
        LevelVoxelDamageManager dstMgr = LevelVoxelDamageManager.get(dstLevel);
        for (MovedEntry entry : entries) {
            dstMgr.restoreMovedDamage(entry.dstPos(), entry.damage());
        }
    }

    /**
     * 按水平绕 Y 轴的 {@link Rotation} 旋转单个方块的 {@code 16×16×16} 微体素空洞掩码。
     *
     * @param mask     原始 {@code long[64]} 空洞掩码
     * @param rotation Minecraft 方块水平旋转枚举
     * @return 旋转后的新掩码（{@link Rotation#NONE} 时返回原数组引用）
     */
    public static long @NotNull [] rotateMaskY(long @NotNull [] mask, @NotNull Rotation rotation) {
        if (rotation == Rotation.NONE) return mask;
        long[] out = new long[VoxelBitMath.WORD_COUNT];
        int words = Math.min(mask.length, VoxelBitMath.WORD_COUNT);
        for (int w = 0; w < words; w++) {
            long word = mask[w];
            while (word != 0L) {
                int bit = Long.numberOfTrailingZeros(word);
                int idx = (w << 6) | bit;
                int lx = idx & 15;
                int ly = (idx >>> 4) & 15;
                int lz = (idx >>> 8) & 15;
                int nx;
                int nz;
                switch (rotation) {
                    case CLOCKWISE_90 -> {
                        nx = 15 - lz;
                        nz = lx;
                    }
                    case CLOCKWISE_180 -> {
                        nx = 15 - lx;
                        nz = 15 - lz;
                    }
                    case COUNTERCLOCKWISE_90 -> {
                        nx = lz;
                        nz = 15 - lx;
                    }
                    default -> {
                        nx = lx;
                        nz = lz;
                    }
                }
                VoxelBitMath.setBit(out, nx, ly, nz);
                word &= word - 1L;
            }
        }
        return out;
    }

    private static @NotNull BlockVoxelDamage rotateDamageY(
        @NotNull BlockVoxelDamage snap,
        @Nullable Rotation rotation
    ) {
        if (rotation == null || rotation == Rotation.NONE) return snap;
        long[] rotated = rotateMaskY(snap.carvedMask, rotation);
        return new BlockVoxelDamage(
            rotated,
            snap.carvedSolidCount,
            1,
            snap.recoverAtGameTime,
            VoxelHalfCollision.UNCHANGED,
            snap.scorchLevel
        );
    }
}
