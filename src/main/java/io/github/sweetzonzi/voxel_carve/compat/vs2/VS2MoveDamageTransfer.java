package io.github.sweetzonzi.voxel_carve.compat.vs2;

import io.github.sweetzonzi.voxel_carve.VoxelCarve;
import io.github.sweetzonzi.voxel_carve.core.BlockVoxelDamage;
import io.github.sweetzonzi.voxel_carve.core.LevelVoxelDamageManager;
import io.github.sweetzonzi.voxel_carve.core.PistonDamageTransfer;
import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelHalfCollision;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import kotlin.Pair;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3dc;
import org.valkyrienskies.core.api.event.ListenableEvent;
import org.valkyrienskies.mod.common.assembly.VSAssemblyEvents;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Valkyrien Skies 2 方块批量搬运（船体组装、船体自动断裂拆分）与单格迁移的微体素损伤同步桥。
 * <p>
 * 覆盖 VS2 的两条方块迁移路径：
 * <ul>
 *     <li><b>批量组装与拆分（{@code ShipAssembler#moveBlocksFromTo} / {@code SplitHandler#split}）</b>：
 *         通过订阅 {@link VSAssemblyEvents} 的 {@code beforeCopy} 与 {@code onPasteAfterBlocksAreLoaded} 事件，
 *         在复制前拍摄源坐标微体素损伤快照并存入事件自带的 {@code tempData}，待目标区块就绪且客户端恢复区块更新后，
 *         按中心整数平移量将损伤还原至目标坐标并清理源侧可能残留的幽灵损伤；</li>
 *     <li><b>单格迁移与拆解（{@code RelocationUtilKt#relocateBlock}）</b>：
 *         通过可选 Mixin 捕获跨区块单格搬运，清理绕过 {@code ServerLevel#onBlockStateChange} 的源格幽灵损伤，
 *         并按 {@link Rotation} 旋转 16×16×16 位图后还原至目标格。</li>
 * </ul>
 * <p>
 * <b>线程安全：</b>所有回调仅在服务端主线程触发；单格搬运帧栈使用 {@link ThreadLocal} 隔离，支持嵌套调用。
 */
public final class VS2MoveDamageTransfer {

    /** 存入 {@link VSAssemblyEvents} {@code tempData} 的微体素搬运快照键。 */
    static final String TEMP_DATA_KEY = "voxel_carve_moved_damage";

    private static final String ENTRIES_KEY = "e";
    private static final String POS_KEY = "p";

    private static boolean assemblyEventsRegistered = false;

    private static final class RelocateStack {
        int depth = 0;
        BlockVoxelDamage[] slots = new BlockVoxelDamage[4];

        void push(@Nullable BlockVoxelDamage snapshot) {
            if (depth >= slots.length) {
                slots = Arrays.copyOf(slots, slots.length << 1);
            }
            slots[depth++] = snapshot;
        }

        @Nullable BlockVoxelDamage pop() {
            if (depth <= 0) return null;
            BlockVoxelDamage snapshot = slots[--depth];
            slots[depth] = null;
            return snapshot;
        }
    }

    private static final ThreadLocal<RelocateStack> RELOCATE_STACK = ThreadLocal.withInitial(RelocateStack::new);

    private VS2MoveDamageTransfer() {
    }

    /**
     * 向 VS2 {@link VSAssemblyEvents} 注册批量组装与断裂拆分的微体素损伤迁移监听（幂等）。
     */
    @SuppressWarnings("unchecked")
    static void registerAssemblyEvents() {
        if (assemblyEventsRegistered) return;
        assemblyEventsRegistered = true;

        try {
            // VSAssemblyEvents getter 返回 EventEmitterImpl（位于未列入 compileOnly 的 vs-core util jar），
            // 但其实现了已在 vs-core api jar 中的 ListenableEvent，初始化期一次反射取值后即走强类型回调。
            Method getBeforeCopy = VSAssemblyEvents.class.getMethod("getBeforeCopy");
            Method getAfterPaste = VSAssemblyEvents.class.getMethod("getOnPasteAfterBlocksAreLoaded");
            ListenableEvent<VSAssemblyEvents.BeforeCopy> beforeCopyEvent =
                (ListenableEvent<VSAssemblyEvents.BeforeCopy>) getBeforeCopy.invoke(VSAssemblyEvents.INSTANCE);
            ListenableEvent<VSAssemblyEvents.OnPasteAfterBlocksAreLoaded> afterPasteEvent =
                (ListenableEvent<VSAssemblyEvents.OnPasteAfterBlocksAreLoaded>) getAfterPaste.invoke(VSAssemblyEvents.INSTANCE);

            beforeCopyEvent.on((Consumer<VSAssemblyEvents.BeforeCopy>) VS2MoveDamageTransfer::onBeforeCopy);
            afterPasteEvent.on((Consumer<VSAssemblyEvents.OnPasteAfterBlocksAreLoaded>) VS2MoveDamageTransfer::onPasteAfterBlocksAreLoaded);
        } catch (Throwable t) {
            VoxelCarve.LOGGER.warn("Failed to subscribe to VSAssemblyEvents for voxel damage transfer: {}", t.getMessage());
        }
    }

    /**
     * {@code VSAssemblyEvents.beforeCopy} 回调：在 VS2 复制并清除源方块前拍摄全部受损坐标快照并写入 {@code tempData}。
     *
     * @param event VS2 复制前事件
     */
    static void onBeforeCopy(@NotNull VSAssemblyEvents.BeforeCopy event) {
        ServerLevel level = event.getLevel();
        Set<BlockPos> positions = event.getBlockPositions();
        Map<String, CompoundTag> tempData = event.getTempData();
        if (level == null || positions == null || positions.isEmpty() || tempData == null) return;

        LevelVoxelDamageManager mgr = LevelVoxelDamageManager.getOrNull(level);
        if (mgr == null || !mgr.hasAnyDamagedBlocks()) return;

        Long2ObjectOpenHashMap<BlockVoxelDamage> snapshots = null;
        for (BlockPos srcPos : positions) {
            if (srcPos == null) continue;
            BlockVoxelDamage snap = mgr.snapshotBlockDamage(srcPos);
            if (snap == null) continue;
            if (snapshots == null) {
                snapshots = new Long2ObjectOpenHashMap<>();
            }
            snapshots.put(srcPos.asLong(), snap);
        }
        if (snapshots == null || snapshots.isEmpty()) return;

        CompoundTag encoded = encodeMovedDamages(snapshots);
        if (encoded != null) {
            tempData.put(TEMP_DATA_KEY, encoded);
        }
    }

    /**
     * {@code VSAssemblyEvents.onPasteAfterBlocksAreLoaded} 回调：在目标方块就绪且区块更新恢复后，
     * 按整数平移量还原微体素损伤并清理源侧已变空气格的残留损伤。
     *
     * @param event VS2 粘贴完成事件
     */
    static void onPasteAfterBlocksAreLoaded(@NotNull VSAssemblyEvents.OnPasteAfterBlocksAreLoaded event) {
        Map<String, CompoundTag> tempData = event.getTempData();
        if (tempData == null) return;
        CompoundTag rootTag = tempData.get(TEMP_DATA_KEY);
        if (rootTag == null) return;

        ServerLevel level = event.getLevel();
        Pair<Vector3dc, Vector3dc> centerPair = event.getCenterPosition();
        if (level == null || centerPair == null || centerPair.getFirst() == null || centerPair.getSecond() == null) {
            return;
        }

        Long2ObjectOpenHashMap<BlockVoxelDamage> snapshots = decodeMovedDamages(rootTag);
        if (snapshots.isEmpty()) return;

        Vector3dc oldCenter = centerPair.getFirst();
        Vector3dc newCenter = centerPair.getSecond();
        BlockPos delta = computeIntegerDelta(
            oldCenter.x(), oldCenter.y(), oldCenter.z(),
            newCenter.x(), newCenter.y(), newCenter.z()
        );

        LevelVoxelDamageManager mgr = LevelVoxelDamageManager.get(level);
        BlockPos.MutableBlockPos srcPos = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos dstPos = new BlockPos.MutableBlockPos();
        ObjectIterator<Long2ObjectMap.Entry<BlockVoxelDamage>> it = snapshots.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            Long2ObjectMap.Entry<BlockVoxelDamage> entry = it.next();
            long srcKey = entry.getLongKey();
            BlockVoxelDamage damage = entry.getValue();
            if (damage == null || damage.isEmpty()) continue;

            srcPos.set(srcKey);
            if (level.getBlockState(srcPos).isAir()) {
                mgr.clearBlock(srcPos.immutable());
            }
            dstPos.set(
                srcPos.getX() + delta.getX(),
                srcPos.getY() + delta.getY(),
                srcPos.getZ() + delta.getZ()
            );
            mgr.restoreMovedDamage(dstPos.immutable(), damage);
        }
    }

    /**
     * 在 {@code RelocationUtilKt#relocateBlock} 执行前压入搬运帧并拍摄源方块微体素损伤快照。
     *
     * @param fromChunk 源区块
     * @param from      源方块坐标
     */
    public static void beginRelocate(@NotNull LevelChunk fromChunk, @NotNull BlockPos from) {
        BlockVoxelDamage snapshot = null;
        if (fromChunk.getLevel() instanceof ServerLevel srcLevel) {
            LevelVoxelDamageManager mgr = LevelVoxelDamageManager.getOrNull(srcLevel);
            if (mgr != null && mgr.hasAnyDamagedBlocks()) {
                snapshot = mgr.snapshotBlockDamage(from);
            }
        }
        RELOCATE_STACK.get().push(snapshot);
    }

    /**
     * 在 {@code RelocationUtilKt#relocateBlock} 返回时弹出搬运帧，清理源格幽灵损伤并按旋转还原至目标格。
     *
     * @param fromChunk 源区块
     * @param from      源方块坐标
     * @param toChunk   目标区块
     * @param to        目标方块坐标
     * @param rotation  搬运期间施加的绕 Y 轴离散旋转
     */
    public static void endRelocate(
        @NotNull LevelChunk fromChunk,
        @NotNull BlockPos from,
        @NotNull LevelChunk toChunk,
        @NotNull BlockPos to,
        @NotNull Rotation rotation
    ) {
        BlockVoxelDamage snapshot = RELOCATE_STACK.get().pop();
        if (snapshot == null || snapshot.isEmpty()) return;

        if (fromChunk.getLevel() instanceof ServerLevel srcLevel && fromChunk.getBlockState(from).isAir()) {
            LevelVoxelDamageManager srcMgr = LevelVoxelDamageManager.getOrNull(srcLevel);
            if (srcMgr != null) {
                srcMgr.clearBlock(from);
            }
        }
        if (toChunk.getLevel() instanceof ServerLevel dstLevel) {
            BlockVoxelDamage rotated = rotateDamageY(snapshot, rotation);
            LevelVoxelDamageManager.get(dstLevel).restoreMovedDamage(to, rotated);
        }
    }

    /**
     * 将源坐标到微体素损伤快照的映射编码为原生 {@link CompoundTag}，用于随 VS2 事件 {@code tempData} 跨 tick 传递。
     *
     * @param snapshots 源坐标（{@link BlockPos#asLong()}）到损伤快照的映射
     * @return 编码后的根标签；无有效条目时返回 {@code null}
     */
    static @Nullable CompoundTag encodeMovedDamages(@NotNull Long2ObjectMap<BlockVoxelDamage> snapshots) {
        if (snapshots.isEmpty()) return null;
        ListTag list = new ListTag();
        for (Long2ObjectMap.Entry<BlockVoxelDamage> entry : snapshots.long2ObjectEntrySet()) {
            BlockVoxelDamage damage = entry.getValue();
            if (damage == null || damage.isEmpty()) continue;
            CompoundTag item = new CompoundTag();
            item.putLong(POS_KEY, entry.getLongKey());
            PistonDamageTransfer.writeNbt(item, damage);
            if (item.contains(PistonDamageTransfer.NBT_KEY, Tag.TAG_COMPOUND)) {
                list.add(item);
            }
        }
        if (list.isEmpty()) return null;
        CompoundTag root = new CompoundTag();
        root.put(ENTRIES_KEY, list);
        return root;
    }

    /**
     * 从 {@link #encodeMovedDamages} 生成的 {@link CompoundTag} 解码全部源坐标与微体素损伤快照。
     *
     * @param rootTag 编码后的根标签
     * @return 源坐标（{@link BlockPos#asLong()}）到损伤快照的映射
     */
    static @NotNull Long2ObjectOpenHashMap<BlockVoxelDamage> decodeMovedDamages(@NotNull CompoundTag rootTag) {
        Long2ObjectOpenHashMap<BlockVoxelDamage> out = new Long2ObjectOpenHashMap<>();
        if (!rootTag.contains(ENTRIES_KEY, Tag.TAG_LIST)) return out;
        ListTag list = rootTag.getList(ENTRIES_KEY, Tag.TAG_COMPOUND);
        for (int i = 0; i < list.size(); i++) {
            CompoundTag item = list.getCompound(i);
            if (!item.contains(POS_KEY, Tag.TAG_LONG)) continue;
            BlockVoxelDamage damage = PistonDamageTransfer.readNbt(item);
            if (damage == null || damage.isEmpty()) continue;
            out.put(item.getLong(POS_KEY), damage);
        }
        return out;
    }

    /**
     * 根据搬运前后结构中心计算精确的整数方块平移向量。
     *
     * @param oldX 旧结构中心 X
     * @param oldY 旧结构中心 Y
     * @param oldZ 旧结构中心 Z
     * @param newX 新结构中心 X
     * @param newY 新结构中心 Y
     * @param newZ 新结构中心 Z
     * @return 整数方块偏移 {@code (dx, dy, dz)}
     */
    static @NotNull BlockPos computeIntegerDelta(
        double oldX, double oldY, double oldZ,
        double newX, double newY, double newZ
    ) {
        return new BlockPos(
            (int) Math.round(newX - oldX),
            (int) Math.round(newY - oldY),
            (int) Math.round(newZ - oldZ)
        );
    }

    /**
     * 将 16×16×16 块内微体素空洞位图绕 Y 轴按原版 {@link Rotation} 旋转。
     *
     * @param srcMask  源 64-long 空洞位图
     * @param rotation 原版绕 Y 轴离散旋转（顺时针俯视角度）
     * @return 旋转后的新 64-long 位图；{@link Rotation#NONE} 时返回源位图副本
     */
    static long @NotNull [] rotateMaskY(long @NotNull [] srcMask, @NotNull Rotation rotation) {
        if (rotation == Rotation.NONE) {
            return Arrays.copyOf(srcMask, VoxelBitMath.WORD_COUNT);
        }
        long[] dst = new long[VoxelBitMath.WORD_COUNT];
        for (int lz = 0; lz < VoxelBitMath.GRID_SIZE; lz++) {
            for (int ly = 0; ly < VoxelBitMath.GRID_SIZE; ly++) {
                int rowBase = (ly << 4) + (lz << 8);
                for (int lx = 0; lx < VoxelBitMath.GRID_SIZE; lx++) {
                    if (!VoxelBitMath.isBitSet(srcMask, rowBase + lx)) continue;
                    int rx;
                    int rz;
                    switch (rotation) {
                        case CLOCKWISE_90 -> {
                            rx = 15 - lz;
                            rz = lx;
                        }
                        case CLOCKWISE_180 -> {
                            rx = 15 - lx;
                            rz = 15 - lz;
                        }
                        case COUNTERCLOCKWISE_90 -> {
                            rx = lz;
                            rz = 15 - lx;
                        }
                        default -> {
                            rx = lx;
                            rz = lz;
                        }
                    }
                    VoxelBitMath.setBit(dst, rx, ly, rz);
                }
            }
        }
        return dst;
    }

    /**
     * 将搬运中的 {@link BlockVoxelDamage} 按原版 {@link Rotation} 旋转并返回新快照。
     *
     * @param damage   源损伤快照
     * @param rotation 绕 Y 轴离散旋转
     * @return 旋转后的损伤快照（{@link Rotation#NONE} 时直接返回原对象）
     */
    static @NotNull BlockVoxelDamage rotateDamageY(@NotNull BlockVoxelDamage damage, @NotNull Rotation rotation) {
        if (rotation == Rotation.NONE) return damage;
        long[] rotatedMask = rotateMaskY(damage.carvedMask, rotation);
        return new BlockVoxelDamage(
            rotatedMask,
            damage.carvedSolidCount,
            1,
            damage.recoverAtGameTime,
            VoxelHalfCollision.UNCHANGED,
            damage.scorchLevel
        );
    }
}
