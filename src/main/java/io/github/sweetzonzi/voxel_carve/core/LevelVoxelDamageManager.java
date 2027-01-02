package io.github.sweetzonzi.voxel_carve.core;

import io.github.sweetzonzi.voxel_carve.api.VoxelBlockProvider;
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile;
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveResult;
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveTags;
import io.github.sweetzonzi.voxel_carve.api.VoxelFieldCarve;
import io.github.sweetzonzi.voxel_carve.api.VoxelFieldResult;
import io.github.sweetzonzi.voxel_carve.api.VoxelSliceVisitor;
import io.github.sweetzonzi.voxel_carve.api.VoxelSpaceProvider;
import io.github.sweetzonzi.voxel_carve.api.VoxelTread;
import io.github.sweetzonzi.voxel_carve.api.async.VoxelCarveOpMeta;
import io.github.sweetzonzi.voxel_carve.api.async.VoxelDamageListener;
import io.github.sweetzonzi.voxel_carve.network.SectionVoxelDamagePayload;
import io.github.sweetzonzi.voxel_carve.network.SectionVoxelOpsPayload;
import io.github.sweetzonzi.voxel_carve.network.VoxelCarveNetwork;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.HoneycombItem;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ConcretePowderBlock;
import net.minecraft.world.level.block.CoralBlock;
import net.minecraft.world.level.block.NyliumBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.SpreadingSnowyDirtBlock;
import net.minecraft.world.level.block.WeatheringCopper;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;

import static io.github.sweetzonzi.voxel_carve.network.SectionVoxelOpsPayload.COLLAPSE;

/**
 * 服务端主线程的微体素地形破坏管理器（每个 {@link ServerLevel} 对应一份实例）。
 * <p>
 * 职责范围：
 * <ul>
 *     <li>维护挂在 {@link LevelChunk} 上的 {@link ChunkVoxelDamage} 权威空洞状态与半格碰撞降采样缓存；</li>
 *     <li>接收主线程直接雕刻请求，以及来自物理/弹道工作线程的无锁队列请求（{@link #enqueuePendingDelta}、{@link #enqueueAsyncPrimitive}）；</li>
 *     <li>按世界时钟节拍统一推进区块级微体素向心恢复，并通过 {@link ChunkVoxelDamage#earliestRecoverAt} 实现 O(1) 快速跳过；</li>
 *     <li>将最小增量操作原语或兜底位图同步至追踪区块的客户端，并向已注册的 {@link VoxelDamageListener} 广播变更。</li>
 * </ul>
 * <p>
 * 线程安全契约：
 * <ul>
 *     <li>{@link #get}、{@link #getOrNull}、{@link #remove}、{@link #registerListener}、{@link #unregisterListener}、
 *         {@link #enqueuePendingDelta}、{@link #enqueueAsyncPrimitive}、{@link #hasAnyDamagedBlocks}、
 *         {@link #getReducedHalfMaskThreadSafe} 均为线程安全，可供服务端光照线程或物理工作线程直接调用；</li>
 *     <li>其余雕刻、查询、恢复、同步与区块生命周期方法均假定仅在服务端主线程调用。</li>
 * </ul>
 */
public final class LevelVoxelDamageManager {

    private static final Map<ServerLevel, LevelVoxelDamageManager> MANAGERS =
        Collections.synchronizedMap(new WeakHashMap<>());

    private static final CopyOnWriteArrayList<VoxelDamageListener> LISTENERS = new CopyOnWriteArrayList<>();

    private static volatile @Nullable ClientVoxelQueryBridge clientQueryBridge = null;

    private static final int[] PRUNE_DX = {-1, 1, 0, 0, 0, 0};
    private static final int[] PRUNE_DY = {0, 0, -1, 1, 0, 0};
    private static final int[] PRUNE_DZ = {0, 0, 0, 0, -1, 1};

    /**
     * 客户端查询桥接接口（仅由客户端初始化模块注入，避免公共/服务端代码直接引用客户端类）。
     */
    public interface ClientVoxelQueryBridge {

        /**
         * 判断指定客户端维度当前是否存在任意受损方块。
         *
         * @param level 客户端世界实例
         * @return 存在受损方块时返回 {@code true}
         */
        boolean hasAnyDamage(@NotNull Level level);

        /**
         * 判断客户端指定方块坐标是否存在微体素空洞损伤。
         *
         * @param level 客户端世界实例
         * @param pos   方块坐标
         * @return 存在空洞损伤时返回 {@code true}
         */
        boolean hasDamage(@NotNull Level level, @NotNull BlockPos pos);

        /**
         * 读取客户端指定方块的 16³ 空洞位图（64 个 {@code long}）。
         *
         * @param level 客户端世界实例
         * @param bx    方块世界 X 坐标
         * @param by    方块世界 Y 坐标
         * @param bz    方块世界 Z 坐标
         * @return 空洞位图；未受损时返回 {@code null}
         */
        @Nullable long[] getHoleMask(@NotNull Level level, int bx, int by, int bz);

        /**
         * 读取客户端指定方块的 2×2×2 半格碰撞掩码。
         *
         * @param level 客户端世界实例
         * @param bx    方块世界 X 坐标
         * @param by    方块世界 Y 坐标
         * @param bz    方块世界 Z 坐标
         * @return 有效半格碰撞掩码（{@code 0..254}），或 {@link VoxelHalfCollision#UNCHANGED}
         */
        int getEffectiveHalfMask(@NotNull Level level, int bx, int by, int bz);

        /**
         * 导出客户端指定 Section 内所有已变形半格碰撞掩码的副本（键为 Section 内局部索引）。
         *
         * @param sectionPos 目标 Section 坐标
         * @return 局部索引到半格掩码的映射；无变形方块时返回 {@code null}
         */
        @Nullable Int2IntOpenHashMap buildSectionCollisionHalfMasks(@NotNull SectionPos sectionPos);

        /**
         * 清理客户端指定区块的全部微体素损伤快照与表面焦痕（仅客户端主线程调用）。
         *
         * @param level    客户端世界实例
         * @param chunkPos 待清理的区块坐标
         */
        void clearChunk(@NotNull Level level, @NotNull ChunkPos chunkPos);
    }

    /**
     * 跨线程提交的粗粒度几何原语雕刻请求，由主线程在 {@link #drainAsyncQueue()} 中依次执行。
     */
    public sealed interface AsyncPrimitiveCarve permits
        AsyncPrimitiveCarve.Sphere,
        AsyncPrimitiveCarve.PerBlockSphere,
        AsyncPrimitiveCarve.Cone,
        AsyncPrimitiveCarve.Field {

        /**
         * 合入时重新读取当前方块状态。
         * @param field 已离散化的场
         * @param profile 采样与表现参数
         */
        record Field(VoxelFieldCarve field, VoxelCarveProfile profile) implements AsyncPrimitiveCarve {}

        /**
         * 统一半径球形雕刻请求。
         *
         * @param center  球心世界坐标
         * @param radius  雕刻半径（格）
         * @param profile 雕刻粗糙度、种子与烧灼样式配置
         */
        record Sphere(Vec3 center, float radius, VoxelCarveProfile profile) implements AsyncPrimitiveCarve {}

        /**
         * 逐方块独立半径球形雕刻请求（适合依据抗爆系数差异化削减的爆炸坑）。
         *
         * @param origin     爆炸/雕刻中心世界坐标
         * @param blockRadii 各目标方块坐标到其专属雕刻半径的映射
         * @param profile    雕刻粗糙度、种子与烧灼样式配置
         */
        record PerBlockSphere(Vec3 origin, Map<BlockPos, Float> blockRadii, VoxelCarveProfile profile) implements AsyncPrimitiveCarve {}

        /**
         * 截锥体（含等径隧道）雕刻请求。
         *
         * @param start       起点世界坐标
         * @param end         终点世界坐标
         * @param startRadius 起点截面半径（格）
         * @param endRadius   终点截面半径（格）
         * @param profile     雕刻粗糙度、种子与烧灼样式配置
         */
        record Cone(Vec3 start, Vec3 end, float startRadius, float endRadius, VoxelCarveProfile profile) implements AsyncPrimitiveCarve {}
    }

    /**
     * 获取当前已注入的客户端查询桥接实现（纯服务端环境下为 {@code null}）。
     *
     * @return 客户端查询桥接实例，未注册时返回 {@code null}
     */
    public static @Nullable ClientVoxelQueryBridge getClientQueryBridge() {
        return clientQueryBridge;
    }

    /**
     * 注入或清除客户端查询桥接实现。
     *
     * @param bridge 客户端查询桥接实例，或 {@code null}
     */
    public static void setClientQueryBridge(@Nullable ClientVoxelQueryBridge bridge) {
        clientQueryBridge = bridge;
    }

    /**
     * 注册全局微体素损伤/碰撞变更监听器（幂等去重，线程安全）。
     *
     * @param listener 监听器实例
     */
    public static void registerListener(@NotNull VoxelDamageListener listener) {
        LISTENERS.addIfAbsent(listener);
    }

    /**
     * 注销已注册的全局微体素损伤/碰撞变更监听器（线程安全）。
     *
     * @param listener 监听器实例
     */
    public static void unregisterListener(@NotNull VoxelDamageListener listener) {
        LISTENERS.remove(listener);
    }

    /**
     * 向全部已注册监听器广播客户端 Section 半格碰撞发生变更。
     *
     * @param level      客户端世界实例
     * @param sectionPos 发生碰撞变更的 Section 坐标
     */
    public static void notifyClientCollisionChanged(@NotNull Level level, @NotNull SectionPos sectionPos) {
        if (LISTENERS.isEmpty()) return;
        for (VoxelDamageListener listener : LISTENERS) {
            listener.onClientSectionCollisionChanged(level, sectionPos);
        }
    }

    /**
     * 获取或创建指定服务端维度对应的微体素破坏管理器（线程安全）。
     *
     * @param level 服务端世界实例
     * @return 对应维度的管理器实例
     */
    public static @NotNull LevelVoxelDamageManager get(@NotNull ServerLevel level) {
        return MANAGERS.computeIfAbsent(level, LevelVoxelDamageManager::new);
    }

    /**
     * 尝试获取指定维度已存在的服务端管理器，不存在或为客户端世界时返回 {@code null}（线程安全）。
     *
     * @param level 任意世界实例
     * @return 已存在的服务端管理器，或 {@code null}
     */
    public static @Nullable LevelVoxelDamageManager getOrNull(@NotNull Level level) {
        return (level instanceof ServerLevel sl) ? MANAGERS.get(sl) : null;
    }

    /**
     * 在维度卸载时释放该维度对应的管理器实例（线程安全）。
     *
     * @param level 即将卸载的服务端世界
     */
    public static void remove(@NotNull ServerLevel level) {
        MANAGERS.remove(level);
    }

    /**
     * {@code ServerLevelVoxelDamageMixin.onBlockStateChange} 钩子入口：当方块状态发生变化时，
     * 兼容的原位自然演替（如草/菌丝蔓延与退化、积雪、树叶距离、红石矿点亮、铜氧化等）保留现有微体素损伤；
     * 其余异质替换、几何改变或变为不可雕刻方块时清除残留损伤。
     * <p>
     * 线程安全保护：仅在存在受损方块且处于服务端主线程时执行，严禁在世界生成工作线程
     * （{@code WorldGenRegion.setBlock}）中回派主线程查区块，避免 ABBA 死锁。
     *
     * @param level    服务端世界
     * @param pos      发生状态变更的方块坐标
     * @param oldState 旧方块状态
     * @param newState 新方块状态
     */
    public static void onBlockStateChanged(
        @NotNull ServerLevel level,
        @NotNull BlockPos pos,
        @NotNull BlockState oldState,
        @NotNull BlockState newState
    ) {
        if (oldState == newState) return;
        LevelVoxelDamageManager mgr = MANAGERS.get(level);
        if (mgr == null) return;
        // 严禁在世界生成工作线程（WorldGenRegion.setBlock）中回派主线程查区块，避免 ABBA 死锁
        if (!mgr.hasAnyDamagedBlocks() || !level.getServer().isSameThread()) return;
        mgr.handleBlockStateChanged(pos, oldState, newState);
    }

    /**
     * 判断两次方块状态变更是否属于兼容的原位演替（实心几何完全一致且语义同体），
     * 允许原地保留微体素损伤而无需额外重算碰撞、计数或下发网络包。
     * <p>
     * 覆盖范围：同方块属性变更（如 {@code snowy} / {@code lit} / 树叶 {@code distance}）、
     * 草/菌丝/泥土表层演替、下界菌岩/下界岩演替、同基块铜氧化与打蜡/除蜡、
     * 珊瑚块枯死、混凝土粉末固化、海绵干湿切换以及幽匿蔓延。
     *
     * @param oldState 方块更新前的状态
     * @param newState 方块更新后的状态
     * @return 若可安全原地保留微体素损伤则返回 {@code true}
     */
    public static boolean isCompatibleStateTransition(@NotNull BlockState oldState, @NotNull BlockState newState) {
        if (oldState == newState) return true;
        if (newState.isAir() || newState.hasBlockEntity() || newState.getRenderShape() != RenderShape.MODEL) {
            return false;
        }
        VoxelSolidMaskCache.Entry oldSolid = VoxelSolidMaskCache.get(oldState);
        VoxelSolidMaskCache.Entry newSolid = VoxelSolidMaskCache.get(newState);
        if (newSolid.solidCount <= 0) return false;
        if (oldSolid != newSolid && !Arrays.equals(oldSolid.mask, newSolid.mask)) {
            return false;
        }

        Block oldBlock = oldState.getBlock();
        Block newBlock = newState.getBlock();
        if (oldBlock == newBlock) return true;
        if (isSoilSurfaceVariant(oldState) && isSoilSurfaceVariant(newState)) return true;
        if (isNetherSoilVariant(oldBlock) && isNetherSoilVariant(newBlock)) return true;
        if (isSameCopperFamily(oldBlock, newBlock)) return true;
        if (isCoralDeathTransition(oldBlock, newBlock)) return true;
        if (isConcreteSolidifyTransition(oldBlock, newBlock)) return true;
        if ((oldBlock == Blocks.SPONGE && newBlock == Blocks.WET_SPONGE)
            || (oldBlock == Blocks.WET_SPONGE && newBlock == Blocks.SPONGE)) {
            return true;
        }
        if (newBlock == Blocks.SCULK && isSculkConvertible(oldState)) return true;
        return false;
    }

    static boolean shouldPreserveDamageOnStateChange(
        @NotNull ServerLevel level,
        @NotNull BlockPos pos,
        @NotNull BlockState oldState,
        @NotNull BlockState newState
    ) {
        if (!isBlockCarvable(level, pos, newState)) return false;
        return isCompatibleStateTransition(oldState, newState);
    }

    private static boolean isSoilSurfaceVariant(BlockState state) {
        Block block = state.getBlock();
        return block instanceof SpreadingSnowyDirtBlock
            || block == Blocks.DIRT
            || block == Blocks.COARSE_DIRT
            || block == Blocks.ROOTED_DIRT
            || block == Blocks.PODZOL
            || block == Blocks.MOSS_BLOCK
            || state.is(BlockTags.DIRT);
    }

    private static boolean isNetherSoilVariant(Block block) {
        return block instanceof NyliumBlock || block == Blocks.NETHERRACK;
    }

    private static boolean isSameCopperFamily(Block oldBlock, Block newBlock) {
        Block oldUnwaxed = HoneycombItem.WAX_OFF_BY_BLOCK.get().get(oldBlock);
        if (oldUnwaxed == null) oldUnwaxed = oldBlock;
        Block newUnwaxed = HoneycombItem.WAX_OFF_BY_BLOCK.get().get(newBlock);
        if (newUnwaxed == null) newUnwaxed = newBlock;
        return WeatheringCopper.getFirst(oldUnwaxed) == WeatheringCopper.getFirst(newUnwaxed);
    }

    private static boolean isCoralDeathTransition(Block oldBlock, Block newBlock) {
        if (!(oldBlock instanceof CoralBlock)) return false;
        ResourceLocation oldKey = BuiltInRegistries.BLOCK.getKey(oldBlock);
        ResourceLocation newKey = BuiltInRegistries.BLOCK.getKey(newBlock);
        return oldKey.getNamespace().equals(newKey.getNamespace())
            && newKey.getPath().equals("dead_" + oldKey.getPath());
    }

    private static boolean isConcreteSolidifyTransition(Block oldBlock, Block newBlock) {
        if (!(oldBlock instanceof ConcretePowderBlock)) return false;
        ResourceLocation oldKey = BuiltInRegistries.BLOCK.getKey(oldBlock);
        ResourceLocation newKey = BuiltInRegistries.BLOCK.getKey(newBlock);
        return oldKey.getNamespace().equals(newKey.getNamespace())
            && oldKey.getPath().equals(newKey.getPath() + "_powder");
    }

    private static boolean isSculkConvertible(BlockState oldState) {
        Block oldBlock = oldState.getBlock();
        return oldBlock == Blocks.STONE
            || oldBlock == Blocks.DEEPSLATE
            || oldBlock == Blocks.DIRT
            || oldBlock == Blocks.GRASS_BLOCK
            || oldState.is(BlockTags.SCULK_REPLACEABLE);
    }

    /**
     * 判断方块状态是否通过数据驱动标签黑/白名单校验（{@link VoxelCarveTags#UNCARVABLE} / {@link VoxelCarveTags#CARVABLE}）。
     * <p>
     * <b>线程安全：</b>基于只读 {@code Holder} 标签集，任意线程安全（含异步工作线程）。
     *
     * @param state 待检查的方块状态
     * @return 允许雕刻返回 {@code true}；被黑名单拒绝或未命中白名单返回 {@code false}
     */
    public static boolean passesBlockTagFilter(@NotNull BlockState state) {
        if (state.is(VoxelCarveTags.UNCARVABLE)) return false;
        if (VoxelDamageSettings.useBlockWhitelist() && !state.is(VoxelCarveTags.CARVABLE)) return false;
        return true;
    }

    /**
     * 判断服务端指定坐标与状态的方块是否允许进行微体素雕刻。
     * <p>
     * 排除空气、带方块实体的方块、非 {@link RenderShape#MODEL} 渲染形态、世界边界外方块、不可破坏方块
     * （{@code destroySpeed < 0}）、未通过 {@link #passesBlockTagFilter} 标签过滤的方块，以及无实心碰撞体素的方块。
     *
     * @param level 服务端世界
     * @param pos   方块坐标
     * @param state 方块状态
     * @return 允许微体素雕刻时返回 {@code true}
     */
    public static boolean isBlockCarvable(@NotNull ServerLevel level, @NotNull BlockPos pos, @NotNull BlockState state) {
        if (state.isAir()) return false;
        if (state.hasBlockEntity()) return false;
        if (state.getRenderShape() != RenderShape.MODEL) return false;
        float destroySpeed = state.getDestroySpeed(level, pos);
        if (destroySpeed < 0f) return false;
        if (!passesBlockTagFilter(state)) return false;
        if (VoxelSolidMaskCache.getSolidCount(state) <= 0) return false;
        VoxelSpaceProvider.ChunkTransform transform = VoxelSpaceRegistry.resolveChunk(level, pos.getX() >> 4, pos.getZ() >> 4);
        if (transform != null) {
            Vec3 worldPos = VoxelSpaceRegistry.toWorldSafe(transform, Vec3.atCenterOf(pos));
            return level.getWorldBorder().isWithinBounds(worldPos.x, worldPos.z);
        }
        return level.getWorldBorder().isWithinBounds(pos);
    }

    /**
     * 无世界上下文的可雕刻性快速判定（供异步工作线程预筛选使用，不检查世界边界）。
     *
     * @param state 目标方块状态
     * @return 静态判定允许雕刻时返回 {@code true}
     */
    public static boolean isBlockStateCarvableStateless(@NotNull BlockState state) {
        if (state.isAir()) return false;
        if (state.hasBlockEntity()) return false;
        if (state.getRenderShape() != RenderShape.MODEL) return false;
        float destroySpeed = state.getDestroySpeed(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        if (destroySpeed < 0f) return false;
        if (!passesBlockTagFilter(state)) return false;
        return VoxelSolidMaskCache.getSolidCount(state) > 0;
    }

    /** 本管理器绑定的服务端世界实例。 */
    public final ServerLevel level;

    /** 已加载区块的微体素损伤表（仅主线程读写，键为 {@code ChunkPos.asLong(cx, cz)}）。 */
    private final Long2ObjectOpenHashMap<ChunkVoxelDamage> chunkDamages = new Long2ObjectOpenHashMap<>();
    /** 区块卸载时尚未落盘的微体素损伤暂存（在紧随其后的 {@code ChunkDataEvent.Save} 中消费并清除）。 */
    private final Long2ObjectOpenHashMap<ChunkVoxelDamage> unloadedPendingSave = new Long2ObjectOpenHashMap<>();
    /** 区块 IO 线程反序列化完成、等待 {@code ChunkEvent.Load} 移交主线程的暂存表。 */
    private final ConcurrentHashMap<Long, ChunkVoxelDamage> pendingLoadedChunks = new ConcurrentHashMap<>();

    private final ConcurrentLinkedQueue<PendingBlockCarve> pendingDeltas = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<AsyncPrimitiveCarve> pendingPrimitives = new ConcurrentLinkedQueue<>();

    private final Long2ObjectOpenHashMap<LongOpenHashSet> dirtyBlocksForClient = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<ArrayList<SectionVoxelOpsPayload.Op>> pendingOpsForClient = new Long2ObjectOpenHashMap<>();
    private final HashSet<LevelChunk> activeRecoveryChunks = new HashSet<>();

    private volatile int totalDamagedBlocks = 0;

    /** 线程安全的半格碰撞已变形方块并发索引（供服务端光照线程无锁 O(1) 查询）。 */
    private final ConcurrentHashMap<Long, Integer> reducedCollisionHalfMasks = new ConcurrentHashMap<>();

    private final MainThreadVoxelBlockProvider mainThreadProvider;

    /**
     * 为指定服务端世界构造微体素破坏管理器。
     *
     * @param level 绑定的服务端世界
     */
    public LevelVoxelDamageManager(@NotNull ServerLevel level) {
        this.level = level;
        this.mainThreadProvider = new MainThreadVoxelBlockProvider(this);
    }

    /**
     * 快速判断本维度当前是否至少存在一个受损方块（无锁 {@code volatile} 读，线程安全）。
     *
     * @return 存在至少一个受损方块时返回 {@code true}
     */
    public boolean hasAnyDamagedBlocks() {
        return totalDamagedBlocks > 0;
    }

    /**
     * 线程安全地查询指定坐标的已变形 2×2×2 半格碰撞掩码（供服务端光照线程无锁 O(1) 调用）。
     *
     * @param posLong {@link BlockPos#asLong()} 编码后的方块坐标
     * @return 半格碰撞掩码（{@code 0..254}），未变形时返回 {@link VoxelHalfCollision#UNCHANGED}
     */
    public int getReducedHalfMaskThreadSafe(long posLong) {
        if (reducedCollisionHalfMasks.isEmpty()) return VoxelHalfCollision.UNCHANGED;
        Integer v = reducedCollisionHalfMasks.get(posLong);
        return v != null ? v : VoxelHalfCollision.UNCHANGED;
    }

    // ==================== 跨线程无锁入队 ====================

    /**
     * 从任意工作线程无锁入队一条单方块预计算增量雕刻记录，待主线程在 {@link #drainAsyncQueue()} 中校验并应用。
     *
     * @param carve 单方块预计算增量记录
     */
    public void enqueuePendingDelta(@NotNull PendingBlockCarve carve) {
        pendingDeltas.add(carve);
    }

    /**
     * 从任意工作线程无锁入队一条粗粒度几何原语雕刻请求，待主线程在 {@link #drainAsyncQueue()} 中执行。
     *
     * @param op 几何原语雕刻请求
     */
    public void enqueueAsyncPrimitive(@NotNull AsyncPrimitiveCarve op) {
        pendingPrimitives.add(op);
    }

    // ==================== 主线程只读查询 ====================

    /**
     * 判断指定方块当前是否记录有微体素空洞损伤（仅主线程调用）。
     *
     * @param pos 方块坐标
     * @return 存在受损记录时返回 {@code true}
     */
    public boolean hasDamage(@NotNull BlockPos pos) {
        ChunkVoxelDamage chunkDamage = chunkDamages.get(ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4));
        return chunkDamage != null && chunkDamage.entries.containsKey(pos.asLong());
    }

    /**
     * 获取指定方块的权威微体素损伤状态（仅主线程调用；调用方不应绕过管理器直接篡改字段）。
     *
     * @param pos 方块坐标
     * @return 受损记录；区块未加载或方块未受损时返回 {@code null}
     */
    public @Nullable BlockVoxelDamage getDamage(@NotNull BlockPos pos) {
        ChunkVoxelDamage chunkDamage = chunkDamages.get(ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4));
        return chunkDamage != null ? chunkDamage.entries.get(pos.asLong()) : null;
    }

    /**
     * 查询指定方块当前生效的 2×2×2 半格碰撞掩码（仅主线程调用）。
     *
     * @param pos 方块坐标
     * @return 半格碰撞掩码（{@code 0..254}），或 {@link VoxelHalfCollision#UNCHANGED}
     */
    public int getEffectiveHalfMask(@NotNull BlockPos pos) {
        BlockVoxelDamage dmg = getDamage(pos);
        return dmg != null ? dmg.effectiveHalfMask : VoxelHalfCollision.UNCHANGED;
    }

    /**
     * 计算指定方块剩余实心微体素占原始实心微体素的比例（仅主线程调用）。
     *
     * @param pos 方块坐标
     * @return 剩余实心比例（{@code [0, 1]}；区块未加载或方块未受损时返回 {@code 1f}，空气/无实心体素时返回 {@code 0f}）
     */
    public float getRemainingSolidRatio(@NotNull BlockPos pos) {
        LevelChunk chunk = getLoadedChunk(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) return 1f;
        BlockState state = getBlockStateFast(chunk, pos.getX(), pos.getY(), pos.getZ());
        if (state == null) return 0f;
        int totalSolid = VoxelSolidMaskCache.getSolidCount(state);
        if (totalSolid <= 0) return 0f;
        BlockVoxelDamage dmg = getExistingDamage(chunk, pos.asLong());
        if (dmg == null) return 1f;
        int remaining = Math.max(0, totalSolid - dmg.carvedSolidCount);
        return (float) remaining / (float) totalSolid;
    }

    /**
     * 沿给定世界线段以微体素切片粒度步进采样实心占比，回调给 {@link VoxelSliceVisitor}（仅主线程调用）。
     *
     * @param start       射线起点世界坐标
     * @param end         射线终点世界坐标
     * @param probeRadius 探测截面半径（格，{@code 0} 表示单微体素细射线）
     * @param visitor     切片回调访问器
     */
    public void walkSolidSlices(@NotNull Vec3 start, @NotNull Vec3 end, float probeRadius, @NotNull VoxelSliceVisitor visitor) {
        mainThreadProvider.reset();
        try {
            VoxelSliceWalker.walk(mainThreadProvider, start, end, probeRadius, visitor);
        } finally {
            mainThreadProvider.reset();
        }
    }

    // ==================== 主线程权威雕刻 ====================

    /**
     * 以统一半径在世界空间中雕刻球形坑洞，随后清理悬空碎渣并向客户端入队紧凑同步原语（仅主线程调用）。
     *
     * @param center  球心世界坐标
     * @param radius  雕刻半径（格，须为有限正数）
     * @param profile 雕刻粗糙度、确定性种子与焦黑/炽热样式配置
     * @return 本次雕刻统计结果；未生效时返回 {@link VoxelCarveResult#EMPTY}
     */
    public @NotNull VoxelCarveResult carveSphere(@NotNull Vec3 center, float radius, @NotNull VoxelCarveProfile profile) {
        VoxelDamageSettings.Snapshot settings = VoxelDamageSettings.current();
        if (!settings.enabled() || !Float.isFinite(radius) || radius <= 0f) return VoxelCarveResult.EMPTY;
        short qRadius = VoxelBitMath.quantizeRadius(radius);
        float effRadius = VoxelBitMath.dequantizeRadius(qRadius);
        if (effRadius <= 0f) return VoxelCarveResult.EMPTY;

        int[] stats = new int[3]; // 0=affected, 1=newlyCarved, 2=collapsed
        BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
        Set<BlockPos> remnants = new HashSet<>();
        ArrayList<BlockPos> survivedPositions = new ArrayList<>(8);
        ArrayList<BlockPos> collapsedPositions = new ArrayList<>(4);

        VoxelCarveMath.forEachBlockInSphere(center, effRadius, profile, (bx, by, bz) -> {
            mutablePos.set(bx, by, bz);
            int outcome = carveSphereSingleBlock(mutablePos, center, effRadius, profile, settings, remnants);
            if (outcome > 0) {
                stats[0]++;
                stats[1] += outcome;
                survivedPositions.add(mutablePos.immutable());
            } else if (outcome < 0) {
                stats[0]++;
                stats[1] += -outcome;
                stats[2]++;
                collapsedPositions.add(mutablePos.immutable());
            }
        });

        PruneBatchResult pruneRes = pruneFloatingBatch(survivedPositions, settings, remnants, Set.of());
        stats[1] += pruneRes.extraPruned;
        stats[2] += pruneRes.extraCollapsed;
        collapsedPositions.addAll(pruneRes.collapsedPositions);

        byte styleByte = profile.packStyleByte();
        replaySections(survivedPositions, remnants).forEach((section, list) -> {
            short[] indices = toShortArray(list);
            short[] radii = new short[indices.length];
            Arrays.fill(radii, qRadius);
            enqueueClientOp(section, new SectionVoxelOpsPayload.Op.PerBlockSphere(
                center.x, center.y, center.z, profile.roughness(), profile.seed(), indices, radii, styleByte,
                profile.surface(), profile.impactEffects(), pruneRes.forSection(section, indices)));
        });
        if (!collapsedPositions.isEmpty() && styleByte != 0) {
            enqueueSurfaceMarksForVoids(collapsedPositions, center, styleByte);
        }
        return stats[0] == 0 ? VoxelCarveResult.EMPTY : new VoxelCarveResult(stats[0], stats[1], stats[2]);
    }

    /**
     * 仅针对单个指定方块执行球形微体素雕刻、悬空碎渣清理及客户端原语入队（仅主线程调用）。
     *
     * @param blockPos 目标方块坐标
     * @param center   球心世界坐标
     * @param radius   雕刻半径（格，须为有限正数）
     * @param profile  雕刻样式配置
     * @return 本次雕刻统计结果；未生效时返回 {@link VoxelCarveResult#EMPTY}
     */
    public @NotNull VoxelCarveResult carveSphereInBlock(
        @NotNull BlockPos blockPos,
        @NotNull Vec3 center,
        float radius,
        @NotNull VoxelCarveProfile profile
    ) {
        VoxelDamageSettings.Snapshot settings = VoxelDamageSettings.current();
        if (!settings.enabled() || !Float.isFinite(radius) || radius <= 0f) return VoxelCarveResult.EMPTY;
        short qRadius = VoxelBitMath.quantizeRadius(radius);
        float effRadius = VoxelBitMath.dequantizeRadius(qRadius);
        if (effRadius <= 0f) return VoxelCarveResult.EMPTY;

        Set<BlockPos> remnants = new HashSet<>();
        int outcome = carveSphereSingleBlock(blockPos, center, effRadius, profile, settings, remnants);
        if (outcome == 0) return VoxelCarveResult.EMPTY;
        byte styleByte = profile.packStyleByte();
        BlockPos immutablePos = blockPos.immutable();
        PruneBatchResult prune = outcome > 0
            ? pruneFloatingBatch(List.of(immutablePos), settings, remnants, Set.of()) : PruneBatchResult.EMPTY;
        boolean collapsed = outcome < 0 || prune.extraCollapsed > 0;
        int carved = Math.abs(outcome) + prune.extraPruned;
        if (collapsed) {
            if (styleByte != 0) enqueueSurfaceMarksForVoids(List.of(immutablePos), center, styleByte);
            if (remnants.isEmpty()) return new VoxelCarveResult(1, carved, 1);
        }
        long secLong = SectionPos.asLong(immutablePos);
        enqueueClientOp(
            secLong,
            new SectionVoxelOpsPayload.Op.PerBlockSphere(
                center.x, center.y, center.z, profile.roughness(), profile.seed(),
                new short[]{targetIndex(immutablePos, collapsed)}, new short[]{qRadius}, styleByte,
                profile.surface(), profile.impactEffects(),
                new VoxelPruneSupport[]{prune.support.get(immutablePos)}
            )
        );
        return new VoxelCarveResult(1, carved, collapsed ? 1 : 0);
    }

    /**
     * 以统一圆心对多块各自指定独立半径执行球形微体素雕刻（常用于按方块抗爆性差异化削减的爆坑），
     * 随后批量清理悬空碎渣并按 Section 聚合下发原语（仅主线程调用）。
     *
     * @param origin     雕刻中心世界坐标
     * @param blockRadii 各目标方块坐标到雕刻半径（格）的映射
     * @param profile    雕刻样式配置
     * @return 本次雕刻统计结果；未生效时返回 {@link VoxelCarveResult#EMPTY}
     */
    public @NotNull VoxelCarveResult carveSpherePerBlock(
        @NotNull Vec3 origin,
        @NotNull Map<BlockPos, Float> blockRadii,
        @NotNull VoxelCarveProfile profile
    ) {
        VoxelDamageSettings.Snapshot settings = VoxelDamageSettings.current();
        if (!settings.enabled() || blockRadii.isEmpty()) return VoxelCarveResult.EMPTY;

        int affected = 0;
        int newlyCarved = 0;
        int collapsed = 0;
        Set<BlockPos> remnants = new HashSet<>();
        ArrayList<BlockPos> survivedPositions = new ArrayList<>(blockRadii.size());
        ArrayList<BlockPos> collapsedPositions = new ArrayList<>(4);
        HashMap<BlockPos, Short> targetRadii = new HashMap<>(blockRadii.size());

        for (Map.Entry<BlockPos, Float> entry : blockRadii.entrySet()) {
            BlockPos pos = entry.getKey();
            Float rawObj = entry.getValue();
            if (pos == null || rawObj == null) continue;
            float rawRadius = rawObj;
            if (!Float.isFinite(rawRadius) || rawRadius <= 0f) continue;
            short qRadius = VoxelBitMath.quantizeRadius(rawRadius);
            float effRadius = VoxelBitMath.dequantizeRadius(qRadius);
            if (effRadius <= 0f) continue;

            int outcome = carveSphereSingleBlock(pos, origin, effRadius, profile, settings, remnants);
            if (outcome != 0) targetRadii.put(pos.immutable(), qRadius);
            if (outcome > 0) {
                affected++;
                newlyCarved += outcome;
                BlockPos imm = pos.immutable();
                survivedPositions.add(imm);
            } else if (outcome < 0) {
                affected++;
                newlyCarved += -outcome;
                collapsed++;
                collapsedPositions.add(pos.immutable());
            }
        }

        PruneBatchResult pruneRes = pruneFloatingBatch(survivedPositions, settings, remnants, Set.of());
        newlyCarved += pruneRes.extraPruned;
        collapsed += pruneRes.extraCollapsed;
        collapsedPositions.addAll(pruneRes.collapsedPositions);

        byte styleByte = profile.packStyleByte();
        replaySections(survivedPositions, remnants).forEach((section, list) -> {
            short[] indices = toShortArray(list);
            short[] radii = new short[indices.length];
            SectionPos sec = SectionPos.of(section);
            for (int i = 0; i < indices.length; i++) radii[i] = targetRadii.get(targetPos(sec, indices[i]));
            enqueueClientOp(section, new SectionVoxelOpsPayload.Op.PerBlockSphere(
                origin.x, origin.y, origin.z, profile.roughness(), profile.seed(), indices, radii, styleByte,
                profile.surface(), profile.impactEffects(), pruneRes.forSection(section, indices)));
        });
        if (!collapsedPositions.isEmpty() && styleByte != 0) {
            enqueueSurfaceMarksForVoids(collapsedPositions, origin, styleByte);
        }
        return affected == 0 ? VoxelCarveResult.EMPTY : new VoxelCarveResult(affected, newlyCarved, collapsed);
    }

    /**
     * 沿线段雕刻等径圆柱通道（等价于起终点半径相等的 {@link #carveCone}，仅主线程调用）。
     *
     * @param start   通道起点世界坐标
     * @param end     通道终点世界坐标
     * @param radius  通道半径（格）
     * @param profile 雕刻样式配置
     * @return 本次雕刻统计结果；未生效时返回 {@link VoxelCarveResult#EMPTY}
     */
    public @NotNull VoxelCarveResult carveTunnel(
        @NotNull Vec3 start,
        @NotNull Vec3 end,
        float radius,
        @NotNull VoxelCarveProfile profile
    ) {
        return carveCone(start, end, radius, radius, profile);
    }

    /**
     * 沿线段雕刻起终点半径可线性渐变的截锥体通道（如穿甲弹入口细、背面崩落宽的弹道孔），
     * 随后清理悬空碎渣并按 Section 入队同步原语（仅主线程调用）。
     *
     * @param start       截锥起点世界坐标
     * @param end         截锥终点世界坐标
     * @param startRadius 起点截面半径（格）
     * @param endRadius   终点截面半径（格）
     * @param profile     雕刻样式配置
     * @return 本次雕刻统计结果；未生效时返回 {@link VoxelCarveResult#EMPTY}
     */
    public @NotNull VoxelCarveResult carveCone(
        @NotNull Vec3 start,
        @NotNull Vec3 end,
        float startRadius,
        float endRadius,
        @NotNull VoxelCarveProfile profile
    ) {
        VoxelDamageSettings.Snapshot settings = VoxelDamageSettings.current();
        if (!settings.enabled()) return VoxelCarveResult.EMPTY;

        int[] stats = new int[3];
        BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
        Set<BlockPos> remnants = new HashSet<>();
        ArrayList<BlockPos> survivedPositions = new ArrayList<>(4);
        ArrayList<BlockPos> collapsedPositions = new ArrayList<>(2);

        VoxelCarveMath.forEachBlockInCone(start, end, startRadius, endRadius, profile, (bx, by, bz) -> {
            mutablePos.set(bx, by, bz);
            int outcome = carveConeSingleBlock(mutablePos, start, end, startRadius, endRadius, profile, settings, remnants);
            if (outcome > 0) {
                stats[0]++;
                stats[1] += outcome;
                survivedPositions.add(mutablePos.immutable());
            } else if (outcome < 0) {
                stats[0]++;
                stats[1] += -outcome;
                stats[2]++;
                collapsedPositions.add(mutablePos.immutable());
            }
        });

        PruneBatchResult pruneRes = pruneFloatingBatch(survivedPositions, settings, remnants, Set.of());
        stats[1] += pruneRes.extraPruned;
        stats[2] += pruneRes.extraCollapsed;
        collapsedPositions.addAll(pruneRes.collapsedPositions);

        byte styleByte = profile.packStyleByte();
        replaySections(survivedPositions, remnants).forEach((section, list) -> {
            short[] indices = toShortArray(list);
            enqueueClientOp(section, new SectionVoxelOpsPayload.Op.ConeCarve(
                start.x, start.y, start.z, end.x, end.y, end.z,
                startRadius, endRadius, profile.roughness(), profile.seed(), indices, styleByte,
                profile.surface(), profile.impactEffects(), pruneRes.forSection(section, indices)));
        });
        if (!collapsedPositions.isEmpty() && styleByte != 0) {
            enqueueSurfaceMarksForVoids(collapsedPositions, start.lerp(end, 0.5), styleByte);
        }
        return stats[0] == 0 ? VoxelCarveResult.EMPTY : new VoxelCarveResult(stats[0], stats[1], stats[2]);
    }

    /**
     * Commit a smooth horizontal stroke on the level thread.
     * @param start start point on the original surface
     * @param end end point at the same height
     * @param width full width in blocks
     * @param depth depth in blocks
     * @param targets authorized positions and expected states
     * @param effects impact feedback
     * @return aggregated damage including pruning
     */
    public VoxelCarveResult carveSurfaceStroke(Vec3 start, Vec3 end, float width, float depth,
                                               Map<BlockPos, BlockState> targets, VoxelCarveProfile.ImpactEffects effects) {
        return carveSurfaceStroke(start, end, width, depth, targets, VoxelCarveProfile.CLEAN.withImpactEffects(effects));
    }

    /**
     * Apply one profile to all authorized columns and to the matching replay operations.
     * @param start start point on the original surface
     * @param end end point at the same height
     * @param width maximum full width in blocks
     * @param depth depth in blocks measured from the original surface
     * @param targets authorized positions and expected states
     * @param profile shared sampling, appearance and feedback parameters
     * @return aggregated damage including pruning
     */
    public VoxelCarveResult carveSurfaceStroke(Vec3 start, Vec3 end, float width, float depth,
                                               Map<BlockPos, BlockState> targets, VoxelCarveProfile profile) {
        return carveSurfaceStroke(start, end, width, depth, targets, profile, null);
    }

    /**
     * Commit a continuous or periodic stroke, preserving the original endpoints in every section.
     * @param start start point on the original surface
     * @param end end point at the same height
     * @param width full width in blocks
     * @param depth maximum depth in blocks
     * @param targets authorized positions and expected states
     * @param profile sampling, appearance and feedback parameters
     * @param tread optional transverse imprint
     * @return aggregate damage including pruning
     */
    public VoxelCarveResult carveSurfaceStroke(Vec3 start, Vec3 end, float width, float depth,
                                               Map<BlockPos, BlockState> targets, VoxelCarveProfile profile,
                                               @Nullable VoxelTread tread) {
        var stroke = VoxelCarveMath.surfaceStroke(start, end, width, depth, tread);
        return stroke == null ? VoxelCarveResult.EMPTY : carveSurface(stroke, targets, profile);
    }

    /**
     * 服务端主线程核实浅槽或刮面的平顶、预期状态与权限，按区段下发同一几何。
     * @param shape 已校验的定点几何
     * @param targets 可写目标及预期状态，至多 64 项
     * @param profile 采样与表现参数
     * @return 实际变化统计
     */
    public VoxelCarveResult carveSurface(VoxelCarveMath.Surface shape, Map<BlockPos, BlockState> targets,
                                         VoxelCarveProfile profile) {
        VoxelDamageSettings.Snapshot settings = VoxelDamageSettings.current();
        if (!settings.enabled() || targets.isEmpty() || targets.size() > 64) return VoxelCarveResult.EMPTY;
        java.util.Objects.requireNonNull(profile, "profile");

        Set<BlockPos> remnants = new HashSet<>();
        List<BlockPos> survivors = new ArrayList<>();
        int scorch = profile.quantizedScorch();
        int carved = 0, collapsed = 0;
        for (var target : targets.entrySet()) {
            BlockPos pos = target.getKey().immutable();
            if (!shape.overlaps(pos.getX(), pos.getY(), pos.getZ())) continue;
            LevelChunk chunk = getLoadedChunk(pos.getX() >> 4, pos.getZ() >> 4);
            if (chunk == null) continue;
            BlockState state = getBlockStateFast(chunk, pos.getX(), pos.getY(), pos.getZ());
            if (state == null || state != target.getValue() || !isBlockCarvable(level, pos, state)) continue;
            var solid = VoxelSolidMaskCache.get(state);
            if (solid.flatTop16 != shape.top16() - pos.getY() * 16) continue;
            BlockVoxelDamage prior = getExistingDamage(chunk, pos.asLong());
            long[] delta = shape.delta(pos, solid.mask, prior == null ? null : prior.carvedMask, profile);
            if (delta == null) continue;
            int result = applyDeltaToBlock(chunk, pos, state, delta, settings, remnants, scorch);
            if (result > 0) survivors.add(pos);
            if (result < 0) collapsed++;
            carved += Math.abs(result);
        }
        if (carved == 0) return VoxelCarveResult.EMPTY;
        PruneBatchResult prune = pruneFloatingBatch(survivors, settings, remnants, Set.of());
        replaySections(survivors, remnants).forEach((section, list) -> {
            short[] ids = toShortArray(list);
            var support = prune.forSection(section, ids);
            enqueueClientOp(section, shape instanceof VoxelCarveMath.Stroke stroke
                ? new SectionVoxelOpsPayload.Op.SurfaceStroke(stroke, ids, profile, support)
                : new SectionVoxelOpsPayload.Op.PatchCarve((SurfacePatch) shape, ids, profile, support));
        });
        return new VoxelCarveResult(survivors.size() + collapsed, carved + prune.extraPruned, collapsed + prune.extraCollapsed);
    }

    /**
     * 服务端主线程按区段汇总可重放的目标，位置排序不受坍塌位影响。
     * @param survivors 直接雕刻后仍有战损的格子，可能因悬空剪枝消失
     * @param remnants 直接雕刻或剪枝后带有残量的坍塌格
     * @return 各区段的有序目标，排除已完全挖空的格子
     */
    private Map<Long, List<Short>> replaySections(List<BlockPos> survivors, Set<BlockPos> remnants) {
        Map<Long, List<Short>> sections = new HashMap<>();
        for (BlockPos pos : survivors) {
            if (!remnants.contains(pos) && hasDamage(pos)) {
                sections.computeIfAbsent(SectionPos.asLong(pos), k -> new ArrayList<>()).add(targetIndex(pos, false));
            }
        }
        for (BlockPos pos : remnants) {
            sections.computeIfAbsent(SectionPos.asLong(pos), k -> new ArrayList<>()).add(targetIndex(pos, true));
        }
        sections.values().forEach(list -> list.sort(Comparator.comparingInt(i -> i & 4095)));
        return sections;
    }

    /**
     * 先求全批原始几何，按确定顺序应用，再冻结邻域修剪。
     * @param field 量化几何和作用范围
     * @param profile 采样与表现参数
     * @return 接管集合与统计
     */
    public @NotNull VoxelFieldResult carveField(
        @NotNull VoxelFieldCarve field, @NotNull VoxelCarveProfile profile
    ) {
        VoxelDamageSettings.Snapshot settings = VoxelDamageSettings.current();
        if (!settings.enabled() || field.targets().isEmpty()) return VoxelFieldResult.EMPTY;
        record Target(BlockPos pos, LevelChunk chunk, BlockState state, long[] delta) {}
        List<Target> targets = new ArrayList<>();
        for (BlockPos pos : field.targets()) {
            LevelChunk chunk = getLoadedChunk(pos.getX() >> 4, pos.getZ() >> 4);
            if (chunk == null) continue;
            BlockState state = getBlockStateFast(chunk, pos.getX(), pos.getY(), pos.getZ());
            if (state == null || !isBlockCarvable(level, pos, state)) continue;
            BlockVoxelDamage existing = getExistingDamage(chunk, pos.asLong());
            long[] delta = VoxelCarveMath.computeFieldDelta(pos, VoxelSolidMaskCache.getMask(state),
                existing == null ? null : existing.carvedMask, null, field, profile);
            targets.add(new Target(pos, chunk, state, delta));
        }
        int affected = 0, carved = 0, collapsed = 0;
        Set<BlockPos> handled = new HashSet<>();
        Set<BlockPos> remnants = new HashSet<>();
        List<BlockPos> survivors = new ArrayList<>();
        List<BlockPos> collapsedPositions = new ArrayList<>();
        for (Target target : targets) {
            BlockPos pos = target.pos;
            LevelChunk chunk = target.chunk;
            if (getBlockStateFast(chunk, pos.getX(), pos.getY(), pos.getZ()) != target.state) continue;
            if (target.delta == null) {
                handled.add(pos);
                continue;
            }
            int blockScorch = VoxelCarveMath.radialScorchLevel(field.origin(), pos, profile.quantizedScorch());
            int outcome = applyDeltaToBlock(chunk, pos, target.state, target.delta, settings, remnants, blockScorch);
            if (outcome == 0) continue;
            handled.add(pos);
            affected++;
            carved += Math.abs(outcome);
            if (outcome < 0) {
                collapsed++;
                collapsedPositions.add(pos);
            } else {
                survivors.add(pos);
            }
        }
        PruneBatchResult prune = pruneFloatingBatch(survivors, settings, remnants, field.assumeEmpty());
        collapsedPositions.addAll(prune.collapsedPositions);
        byte styleByte = profile.packStyleByte();
        replaySections(survivors, remnants).forEach((section, list) -> {
            short[] indices = toShortArray(list);
            enqueueClientOp(section, new SectionVoxelOpsPayload.Op.FieldCarve(field, profile.roughness(),
                profile.seed(), indices, styleByte, profile.surface(), profile.impactEffects(), prune.forSection(section, indices)));
        });
        if (styleByte != 0 && (!collapsedPositions.isEmpty() || !field.assumeEmpty().isEmpty())) {
            List<BlockPos> voids = new ArrayList<>(collapsedPositions.size() + field.assumeEmpty().size());
            voids.addAll(collapsedPositions);
            for (BlockPos assumed : field.assumeEmpty()) {
                LevelChunk c = getLoadedChunk(assumed.getX() >> 4, assumed.getZ() >> 4);
                if (c == null) continue;
                BlockState st = getBlockStateFast(c, assumed.getX(), assumed.getY(), assumed.getZ());
                if (st != null && !st.isAir()) {
                    voids.add(assumed);
                }
            }
            if (!voids.isEmpty()) {
                Vec3 markOrigin = field.origin() != null ? field.origin() : voids.get(0).getCenter();
                enqueueSurfaceMarksForVoids(voids, markOrigin, styleByte);
            }
        }
        return new VoxelFieldResult(new VoxelCarveResult(affected, carved + prune.extraPruned,
            collapsed + prune.extraCollapsed), handled);
    }

    /**
     * 拍摄指定方块当前微体素损伤的独立快照（用于活塞推动搬运；仅主线程调用）。
     *
     * @param pos 源方块坐标
     * @return 独立的损伤快照；未受损或为空位图时返回 {@code null}
     */
    public @Nullable BlockVoxelDamage snapshotBlockDamage(@NotNull BlockPos pos) {
        BlockVoxelDamage existing = getDamage(pos);
        if (existing == null || existing.isEmpty()) return null;
        return new BlockVoxelDamage(
            existing.copyMask(),
            existing.carvedSolidCount,
            1,
            existing.recoverAtGameTime,
            VoxelHalfCollision.UNCHANGED,
            existing.scorchLevel
        );
    }

    /**
     * 将随活塞移动的微体素损伤快照还原到目标坐标（仅主线程调用）。
     * <p>
     * 会按落位后目标方块的实际实心掩码裁剪并重算 {@code carvedSolidCount}、坍塌阈值与半格碰撞掩码，
     * 随后通过 {@link #markDirtyBlock} 向客户端同步完整位图。
     * 不在此处执行悬空碎渣剪枝，因为同批被推的相邻方块可能仍处于 {@code MOVING_PISTON} 过渡态。
     *
     * @param pos     落位后的目标方块坐标
     * @param carried 随移动实体携带的损伤快照
     * @return 成功写入并保留损伤时返回 {@code true}；丢弃或触发整块坍塌时返回 {@code false}
     */
    public boolean restoreMovedDamage(@NotNull BlockPos pos, @NotNull BlockVoxelDamage carried) {
        if (carried.isEmpty()) return false;
        VoxelDamageSettings.Snapshot settings = VoxelDamageSettings.current();
        if (!settings.enabled()) return false;
        LevelChunk chunk = getLoadedChunk(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) return false;
        BlockState state = getBlockStateFast(chunk, pos.getX(), pos.getY(), pos.getZ());
        if (state == null || !isBlockCarvable(level, pos, state)) return false;
        VoxelSolidMaskCache.Entry solidEntry = VoxelSolidMaskCache.get(state);
        if (solidEntry.solidCount <= 0) return false;

        long[] clippedMask = new long[VoxelBitMath.WORD_COUNT];
        int limit = Math.min(Math.min(clippedMask.length, carried.carvedMask.length), solidEntry.mask.length);
        int carvedSolidCount = 0;
        for (int w = 0; w < limit; w++) {
            long word = carried.carvedMask[w] & solidEntry.mask[w];
            clippedMask[w] = word;
            if (word != 0L) {
                carvedSolidCount += Long.bitCount(word);
            }
        }
        if (carvedSolidCount <= 0) return false;

        int remaining = Math.max(0, solidEntry.solidCount - carvedSolidCount);
        float remainingRatio = (float) remaining / (float) solidEntry.solidCount;
        if (remaining == 0 || remainingRatio <= settings.collapseRemainingRatio()) {
            if (settings.dropItemsOnCollapse()) {
                level.destroyBlock(pos, true);
            } else {
                level.removeBlock(pos, false);
            }
            return false;
        }

        long chunkKey = chunk.getPos().toLong();
        ChunkVoxelDamage chunkDamage = chunkDamages.get(chunkKey);
        long posKey = pos.asLong();
        BlockVoxelDamage previous = chunkDamage != null ? chunkDamage.entries.get(posKey) : null;
        if (previous == null && chunkDamage != null && chunkDamage.entries.size() >= settings.maxDamagedBlocksPerChunk()) {
            return false;
        }
        if (chunkDamage == null) {
            chunkDamage = new ChunkVoxelDamage();
            chunkDamages.put(chunkKey, chunkDamage);
        }

        long recoverAt = settings.recoveryDelayTicks() > 0
            ? (carried.recoverAtGameTime > 0L ? carried.recoverAtGameTime : level.getGameTime() + settings.recoveryDelayTicks())
            : 0L;
        int effectiveHalfMask = VoxelHalfCollision.computeEffectiveHalfMask(
            solidEntry, clippedMask, settings.halfVoxelCollisionThreshold()
        );
        BlockVoxelDamage restored = new BlockVoxelDamage(
            clippedMask, carvedSolidCount, 1, recoverAt, effectiveHalfMask, carried.scorchLevel
        );
        chunkDamage.entries.put(posKey, restored);
        if (previous == null) {
            totalDamagedBlocks++;
        }

        int oldHalfMask = previous != null ? previous.effectiveHalfMask : VoxelHalfCollision.UNCHANGED;
        if (effectiveHalfMask != oldHalfMask) {
            if (effectiveHalfMask >= 0) {
                reducedCollisionHalfMasks.put(posKey, effectiveHalfMask);
            } else {
                reducedCollisionHalfMasks.remove(posKey);
            }
            notifyServerCollisionChanged(SectionPos.of(pos));
            level.getLightEngine().checkBlock(pos);
        }

        if (previous != null && previous.recoverAtGameTime > 0L && previous.recoverAtGameTime == chunkDamage.earliestRecoverAt) {
            chunkDamage.recomputeEarliestRecoverAt();
        }
        if (settings.recoveryDelayTicks() > 0 && recoverAt > 0L) {
            chunkDamage.noteRecoverAt(recoverAt);
            activeRecoveryChunks.add(chunk);
        } else if (chunkDamage.earliestRecoverAt == Long.MAX_VALUE) {
            activeRecoveryChunks.remove(chunk);
        }

        chunk.setUnsaved(true);
        markDirtyBlock(pos);
        return true;
    }

    private void handleBlockStateChanged(@NotNull BlockPos pos, @NotNull BlockState oldState, @NotNull BlockState newState) {
        long chunkKey = ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4);
        ChunkVoxelDamage chunkDamage = chunkDamages.get(chunkKey);
        if (chunkDamage == null || !chunkDamage.entries.containsKey(pos.asLong())) return;
        if (shouldPreserveDamageOnStateChange(level, pos, oldState, newState)) return;
        clearBlock(pos);
    }

    /**
     * 清除指定方块的全部微体素损伤记录，同步更新全局计数、半格碰撞索引、光照引擎、
     * {@link ChunkVoxelDamage#earliestRecoverAt} 缓存与客户端清理队列（仅主线程调用）。
     *
     * @param pos 要清除微体素损伤的方块坐标
     */
    public void clearBlock(@NotNull BlockPos pos) {
        if (!hasAnyDamagedBlocks()) return;
        long chunkKey = ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4);
        ChunkVoxelDamage chunkDamage = chunkDamages.get(chunkKey);
        if (chunkDamage == null) return;
        BlockVoxelDamage removed = chunkDamage.entries.remove(pos.asLong());
        if (removed != null) {
            totalDamagedBlocks = Math.max(0, totalDamagedBlocks - 1);
            LevelChunk chunk = getLoadedChunk(pos.getX() >> 4, pos.getZ() >> 4);
            if (chunk != null) {
                chunk.setUnsaved(true);
            }
            SectionPos secPos = SectionPos.of(pos);
            notifyServerDamageChanged(secPos);
            if (removed.effectiveHalfMask >= 0) {
                reducedCollisionHalfMasks.remove(pos.asLong());
                notifyServerCollisionChanged(secPos);
                level.getLightEngine().checkBlock(pos);
            }
            enqueueClientClear(pos);
            if (chunkDamage.entries.isEmpty()) {
                chunkDamage.earliestRecoverAt = Long.MAX_VALUE;
                chunkDamages.remove(chunkKey);
                if (chunk != null) activeRecoveryChunks.remove(chunk);
            } else if (removed.recoverAtGameTime > 0L && removed.recoverAtGameTime == chunkDamage.earliestRecoverAt) {
                if (chunkDamage.recomputeEarliestRecoverAt() == Long.MAX_VALUE && chunk != null) {
                    activeRecoveryChunks.remove(chunk);
                }
            }
        }
    }

    // ==================== 跨线程收集器排空与 Section 快照导出 ====================

    /**
     * 排空由异步工作线程提交的全部待处理增量雕刻与几何原语请求（仅在服务端主线程 tick 中调用）。
     */
    public void drainAsyncQueue() {
        drainPendingDeltas();
        drainPendingPrimitives();
    }

    private void drainPendingDeltas() {
        if (pendingDeltas.isEmpty()) return;
        VoxelDamageSettings.Snapshot settings = VoxelDamageSettings.current();
        LinkedHashMap<VoxelCarveOpMeta, LinkedHashSet<BlockPos>> groupedOps = new LinkedHashMap<>();
        LinkedHashSet<BlockPos> survivedAll = new LinkedHashSet<>();
        Set<BlockPos> remnants = new HashSet<>();
        Set<BlockPos> snapshotOnly = new HashSet<>();

        PendingBlockCarve edit;
        while ((edit = pendingDeltas.poll()) != null) {
            BlockPos pos = edit.blockPos();
            SectionPos secPos = SectionPos.of(pos);
            // 无论有效与否，均通知订阅者该 Section 发生变更，确保工作线程本地 pending 必被清空不残留
            notifyServerDamageChanged(secPos);
            if (!settings.enabled()) continue;
            LevelChunk chunk = getLoadedChunk(pos.getX() >> 4, pos.getZ() >> 4);
            if (chunk == null) continue;
            BlockState currentState = getBlockStateFast(chunk, pos.getX(), pos.getY(), pos.getZ());
            if (currentState == null || !currentState.equals(edit.expectedState())) continue;
            if (!isBlockCarvable(level, pos, currentState)) continue;
            boolean hasOp = edit.opMeta() != null;
            // 可重放的操作持久化客户端解码出的焦黑强度。
            int scorch = hasOp ? VoxelCarveProfile.unpackScorchLevel(edit.opMeta().styleByte()) : edit.scorchLevel();
            boolean replayable = hasOp && !snapshotOnly.contains(pos);
            int outcome = applyDeltaToBlock(chunk, pos, currentState, edit.deltaMask(), settings,
                replayable ? remnants : null, scorch);
            if (!hasOp && outcome != 0) snapshotOnly.add(pos);
            if (outcome > 0) survivedAll.add(pos);
            if (replayable && (outcome > 0 || remnants.contains(pos))) {
                groupedOps.computeIfAbsent(edit.opMeta(), k -> new LinkedHashSet<>()).add(pos);
            }
        }

        PruneBatchResult prune = pruneFloatingBatch(List.copyOf(survivedAll), settings, remnants, Set.of());
        for (BlockPos pos : snapshotOnly) {
            if (remnants.remove(pos)) enqueueClientClear(pos);
        }
        // 同一格可以被多组操作命中，剪枝与坍塌只作用于最后一组。
        Map<BlockPos, VoxelCarveOpMeta> lastGroup = new HashMap<>();
        groupedOps.forEach((meta, positions) -> positions.forEach(pos -> lastGroup.put(pos, meta)));

        for (Map.Entry<VoxelCarveOpMeta, LinkedHashSet<BlockPos>> entry : groupedOps.entrySet()) {
            VoxelCarveOpMeta meta = entry.getKey();
            Long2ObjectOpenHashMap<ArrayList<Short>> secMap = new Long2ObjectOpenHashMap<>();
            for (BlockPos pos : entry.getValue()) {
                if (snapshotOnly.contains(pos) || (!hasDamage(pos) && !remnants.contains(pos))) continue;
                long secLong = SectionPos.asLong(pos);
                short localIdx = targetIndex(pos, remnants.contains(pos) && meta == lastGroup.get(pos));
                secMap.computeIfAbsent(secLong, k -> new ArrayList<>(4)).add(localIdx);
            }
            ObjectIterator<Long2ObjectMap.Entry<ArrayList<Short>>> secIt = secMap.long2ObjectEntrySet().fastIterator();
            while (secIt.hasNext()) {
                Long2ObjectMap.Entry<ArrayList<Short>> e = secIt.next();
                ArrayList<Short> list = e.getValue();
                list.sort(Comparator.comparingInt(i -> i & 4095));
                short[] indices = new short[list.size()];
                for (int i = 0; i < list.size(); i++) indices[i] = list.get(i);

                VoxelPruneSupport[] support = prune.forSection(e.getLongKey(), indices);
                SectionPos sec = SectionPos.of(e.getLongKey());
                for (int i = 0; i < indices.length; i++) {
                    if (support[i] == null) continue;
                    BlockPos pos = targetPos(sec, indices[i]);
                    if (lastGroup.get(pos) != meta) support[i] = null;
                }
                SectionVoxelOpsPayload.Op op;
                if (meta instanceof VoxelCarveOpMeta.Sphere s) {
                    short[] radii = new short[indices.length];
                    java.util.Arrays.fill(radii, s.quantizedRadius());
                    op = new SectionVoxelOpsPayload.Op.PerBlockSphere(
                        s.originX(), s.originY(), s.originZ(),
                        s.roughness(), s.seed(), indices, radii, s.styleByte(), s.surface(), s.impactEffects(), support
                    );
                } else {
                    VoxelCarveOpMeta.Cone c = (VoxelCarveOpMeta.Cone) meta;
                    op = new SectionVoxelOpsPayload.Op.ConeCarve(
                        c.startX(), c.startY(), c.startZ(),
                        c.endX(), c.endY(), c.endZ(),
                        c.startRadius(), c.endRadius(),
                        c.roughness(), c.seed(), indices, c.styleByte(), c.surface(), c.impactEffects(), support
                    );
                }
                enqueueClientOp(e.getLongKey(), op);
            }
        }
    }

    private void drainPendingPrimitives() {
        if (pendingPrimitives.isEmpty()) return;
        AsyncPrimitiveCarve op;
        while ((op = pendingPrimitives.poll()) != null) {
            if (op instanceof AsyncPrimitiveCarve.Sphere s) {
                carveSphere(s.center(), s.radius(), s.profile());
            } else if (op instanceof AsyncPrimitiveCarve.PerBlockSphere p) {
                carveSpherePerBlock(p.origin(), p.blockRadii(), p.profile());
            } else if (op instanceof AsyncPrimitiveCarve.Cone c) {
                carveCone(c.start(), c.end(), c.startRadius(), c.endRadius(), c.profile());
            } else if (op instanceof AsyncPrimitiveCarve.Field f) {
                carveField(f.field(), f.profile());
            }
        }
    }

    /**
     * 拷贝指定 Section 内全部受损方块的空洞位图快照（仅主线程调用，返回独立副本供异步工作线程安全读取）。
     *
     * @param sectionPos 目标 Section 坐标
     * @return Section 内局部索引到空洞位图副本的映射；无受损方块或区块未加载时返回 {@code null}
     */
    public @Nullable Int2ObjectOpenHashMap<long[]> copySectionHoleMasks(@NotNull SectionPos sectionPos) {
        ChunkVoxelDamage chunkDamage = chunkDamages.get(ChunkPos.asLong(sectionPos.x(), sectionPos.z()));
        if (chunkDamage == null || chunkDamage.entries.isEmpty()) return null;

        int targetSectionY = sectionPos.y();
        Int2ObjectOpenHashMap<long[]> map = null;
        ObjectIterator<Long2ObjectMap.Entry<BlockVoxelDamage>> it = chunkDamage.entries.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            Long2ObjectMap.Entry<BlockVoxelDamage> entry = it.next();
            long posLong = entry.getLongKey();
            int by = BlockPos.getY(posLong);
            if ((by >> 4) != targetSectionY) continue;
            int localIdx = VoxelBitMath.sectionLocalIndex(BlockPos.getX(posLong) & 15, by & 15, BlockPos.getZ(posLong) & 15);
            if (map == null) map = new Int2ObjectOpenHashMap<>();
            map.put(localIdx, entry.getValue().copyMask());
        }
        return map;
    }

    /**
     * 拷贝指定 Section 内所有已变形 2×2×2 半格碰撞掩码的快照（仅主线程调用）。
     *
     * @param sectionPos 目标 Section 坐标
     * @return Section 内局部索引到半格碰撞掩码（{@code 0..254}）的映射；禁用变形或无变形方块时返回 {@code null}
     */
    public @Nullable Int2IntOpenHashMap copySectionCollisionHalfMasks(@NotNull SectionPos sectionPos) {
        if (VoxelDamageSettings.halfVoxelCollisionThreshold() <= 0f) return null;
        ChunkVoxelDamage chunkDamage = chunkDamages.get(ChunkPos.asLong(sectionPos.x(), sectionPos.z()));
        if (chunkDamage == null || chunkDamage.entries.isEmpty()) return null;

        int targetSectionY = sectionPos.y();
        Int2IntOpenHashMap map = null;
        ObjectIterator<Long2ObjectMap.Entry<BlockVoxelDamage>> it = chunkDamage.entries.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            Long2ObjectMap.Entry<BlockVoxelDamage> entry = it.next();
            int halfMask = entry.getValue().effectiveHalfMask;
            if (halfMask < 0) continue;
            long posLong = entry.getLongKey();
            int by = BlockPos.getY(posLong);
            if ((by >> 4) != targetSectionY) continue;
            int localIdx = VoxelBitMath.sectionLocalIndex(BlockPos.getX(posLong) & 15, by & 15, BlockPos.getZ(posLong) & 15);
            if (map == null) map = new Int2IntOpenHashMap();
            map.put(localIdx, halfMask);
        }
        return map;
    }

    // ==================== 客户端网络同步与自动恢复 ====================

    /**
     * 将本 tick 累积的客户端操作原语（{@link SectionVoxelOpsPayload}）与兜底位图同步包
     * （{@link SectionVoxelDamagePayload}）统一冲刷发送给追踪各区块的玩家（仅主线程调用）。
     */
    public void flushClientUpdates() {
        if (!pendingOpsForClient.isEmpty()) {
            ObjectIterator<Long2ObjectMap.Entry<ArrayList<SectionVoxelOpsPayload.Op>>> opIt =
                pendingOpsForClient.long2ObjectEntrySet().fastIterator();
            while (opIt.hasNext()) {
                Long2ObjectMap.Entry<ArrayList<SectionVoxelOpsPayload.Op>> entry = opIt.next();
                SectionPos secPos = SectionPos.of(entry.getLongKey());
                ArrayList<SectionVoxelOpsPayload.Op> rawOps = entry.getValue();
                if (rawOps.isEmpty()) continue;
                LevelChunk chunk = getLoadedChunk(secPos.x(), secPos.z());
                if (chunk == null) continue;
                List<SectionVoxelOpsPayload.Op> coalesced = coalesceClearOps(rawOps);
                Collection<ServerPlayer> customPlayers = VoxelSpaceRegistry.getTrackingPlayers(level, chunk.getPos());
                for (SectionVoxelOpsPayload packet : SectionVoxelOpsPayload.split(secPos, coalesced)) {
                    sendToChunkRecipients(chunk, customPlayers, packet);
                }
            }
            pendingOpsForClient.clear();
        }

        if (dirtyBlocksForClient.isEmpty()) return;
        ObjectIterator<Long2ObjectMap.Entry<LongOpenHashSet>> secIt = dirtyBlocksForClient.long2ObjectEntrySet().fastIterator();
        while (secIt.hasNext()) {
            Long2ObjectMap.Entry<LongOpenHashSet> secEntry = secIt.next();
            SectionPos secPos = SectionPos.of(secEntry.getLongKey());
            LevelChunk chunk = getLoadedChunk(secPos.x(), secPos.z());
            if (chunk == null) continue;
            ChunkVoxelDamage chunkDamage = chunkDamages.get(ChunkPos.asLong(secPos.x(), secPos.z()));

            LongOpenHashSet posSet = secEntry.getValue();
            ArrayList<SectionVoxelDamagePayload.BlockEntry> entries = new ArrayList<>(posSet.size());
            LongIterator posIt = posSet.iterator();
            while (posIt.hasNext()) {
                long posLong = posIt.nextLong();
                short localIdx = (short) VoxelBitMath.sectionLocalIndex(
                    BlockPos.getX(posLong) & 15,
                    BlockPos.getY(posLong) & 15,
                    BlockPos.getZ(posLong) & 15
                );
                BlockVoxelDamage dmg = chunkDamage != null ? chunkDamage.entries.get(posLong) : null;
                long[] mask = (dmg == null || dmg.isEmpty()) ? new long[0] : VoxelBitMath.trimTrailingZeros(dmg.carvedMask);
                entries.add(new SectionVoxelDamagePayload.BlockEntry(localIdx, mask, dmg != null ? dmg.scorchLevel : 0));
            }
            if (!entries.isEmpty()) {
                Collection<ServerPlayer> customPlayers = VoxelSpaceRegistry.getTrackingPlayers(level, chunk.getPos());
                sendToChunkRecipients(chunk, customPlayers, new SectionVoxelDamagePayload(secPos, entries));
            }
        }
        dirtyBlocksForClient.clear();
    }

    private void sendToChunkRecipients(
        @NotNull LevelChunk chunk,
        @Nullable Collection<ServerPlayer> customPlayers,
        @NotNull Object packet
    ) {
        if (customPlayers != null) {
            for (ServerPlayer player : customPlayers) {
                if (player != null && player.serverLevel() == level) {
                    VoxelCarveNetwork.sendToPlayer(player, packet);
                }
            }
            return;
        }
        VoxelCarveNetwork.sendToTrackingChunk(chunk, packet);
    }

    /**
     * 按区块坐标向指定玩家补发该区块全部现存微体素损伤快照（仅主线程调用）。
     * 区块未加载或无损伤时为空操作。
     *
     * @param chunkPos 目标区块坐标
     * @param player   目标服务端玩家
     */
    public void syncChunkToPlayer(@NotNull ChunkPos chunkPos, @NotNull ServerPlayer player) {
        LevelChunk chunk = getLoadedChunk(chunkPos.x, chunkPos.z);
        if (chunk != null) {
            sendChunkToPlayer(chunk, player);
        }
    }

    /**
     * 在玩家开始追踪指定区块时，全量下发该区块内所有现存受损方块的位图与焦黑状态（仅主线程调用）。
     *
     * @param chunk  玩家开始追踪的区块
     * @param player 目标服务端玩家
     */
    public void sendChunkToPlayer(@NotNull LevelChunk chunk, @NotNull ServerPlayer player) {
        ChunkVoxelDamage chunkDamage = chunkDamages.get(chunk.getPos().toLong());
        if (chunkDamage == null || chunkDamage.entries.isEmpty()) return;

        Long2ObjectOpenHashMap<ArrayList<SectionVoxelDamagePayload.BlockEntry>> bySection = new Long2ObjectOpenHashMap<>();
        ObjectIterator<Long2ObjectMap.Entry<BlockVoxelDamage>> it = chunkDamage.entries.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            Long2ObjectMap.Entry<BlockVoxelDamage> entry = it.next();
            long posLong = entry.getLongKey();
            long[] trimmed = VoxelBitMath.trimTrailingZeros(entry.getValue().carvedMask);
            if (trimmed.length == 0) continue;
            long secLong = SectionPos.asLong(
                BlockPos.getX(posLong) >> 4,
                BlockPos.getY(posLong) >> 4,
                BlockPos.getZ(posLong) >> 4
            );
            short localIdx = (short) VoxelBitMath.sectionLocalIndex(
                BlockPos.getX(posLong) & 15,
                BlockPos.getY(posLong) & 15,
                BlockPos.getZ(posLong) & 15
            );
            bySection.computeIfAbsent(secLong, k -> new ArrayList<>())
                .add(new SectionVoxelDamagePayload.BlockEntry(localIdx, trimmed, entry.getValue().scorchLevel));
        }

        ObjectIterator<Long2ObjectMap.Entry<ArrayList<SectionVoxelDamagePayload.BlockEntry>>> secIt =
            bySection.long2ObjectEntrySet().fastIterator();
        while (secIt.hasNext()) {
            Long2ObjectMap.Entry<ArrayList<SectionVoxelDamagePayload.BlockEntry>> secEntry = secIt.next();
            VoxelCarveNetwork.sendToPlayer(
                player,
                new SectionVoxelDamagePayload(SectionPos.of(secEntry.getLongKey()), secEntry.getValue())
            );
        }
    }

    /**
     * Forge {@code ChunkDataEvent.Load} 回调：从区块根 NBT 读取微体素损伤并暂存等待主线程 {@link #onChunkLoaded} 接管。
     * <p>
     * <b>线程安全：</b>可在区块 IO 线程安全调用。
     *
     * @param chunkPos 目标区块坐标
     * @param data     区块持久化根 NBT
     */
    public void onChunkDataLoad(@NotNull ChunkPos chunkPos, @NotNull CompoundTag data) {
        ChunkVoxelDamage loaded = ChunkVoxelDamage.readFromChunkTag(data);
        if (loaded != null) {
            pendingLoadedChunks.put(chunkPos.toLong(), loaded);
        }
    }

    /**
     * Forge {@code ChunkDataEvent.Save} 回调：将区块微体素损伤写入区块根 NBT（无损时移除旧键）。
     * <p>
     * 兼容 Forge 1.20.1 区块卸载时 {@code ChunkEvent.Unload} 先于 {@code ChunkDataEvent.Save} 触发的时序，
     * 会同时检查卸载暂存表确保数据无损落盘。
     *
     * @param chunkPos 目标区块坐标
     * @param data     区块持久化根 NBT
     */
    public void onChunkDataSave(@NotNull ChunkPos chunkPos, @NotNull CompoundTag data) {
        long chunkKey = chunkPos.toLong();
        ChunkVoxelDamage chunkDamage = chunkDamages.get(chunkKey);
        if (chunkDamage == null) {
            chunkDamage = unloadedPendingSave.remove(chunkKey);
        }
        if (chunkDamage == null || chunkDamage.isEmpty()) {
            data.remove(ChunkVoxelDamage.NBT_KEY);
            return;
        }
        ListTag list = chunkDamage.writeToNbt();
        if (list.isEmpty()) {
            data.remove(ChunkVoxelDamage.NBT_KEY);
        } else {
            data.put(ChunkVoxelDamage.NBT_KEY, list);
        }
    }

    /**
     * 区块加载完成后校准其中持久化的 {@link ChunkVoxelDamage} 数据（仅主线程调用）：
     * 清理已变为空气的陈旧条目、重算实心挖空计数与半格碰撞索引、为未排期条目补齐恢复时间戳，
     * 并重算 {@link ChunkVoxelDamage#earliestRecoverAt} 以决定是否加入活跃恢复集合。
     *
     * @param chunk 刚完成加载的区块
     */
    public void onChunkLoaded(@NotNull LevelChunk chunk) {
        long chunkKey = chunk.getPos().toLong();
        unloadedPendingSave.remove(chunkKey);
        ChunkVoxelDamage loaded = pendingLoadedChunks.remove(chunkKey);
        ChunkVoxelDamage chunkDamage;
        if (loaded != null) {
            chunkDamages.put(chunkKey, loaded);
            chunkDamage = loaded;
        } else {
            chunkDamage = chunkDamages.get(chunkKey);
            if (chunkDamage == null) return;
        }
        if (chunkDamage.entries.isEmpty()) {
            chunkDamages.remove(chunkKey);
            return;
        }

        float halfThreshold = VoxelDamageSettings.halfVoxelCollisionThreshold();
        ObjectIterator<Long2ObjectMap.Entry<BlockVoxelDamage>> it = chunkDamage.entries.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            Long2ObjectMap.Entry<BlockVoxelDamage> entry = it.next();
            long posLong = entry.getLongKey();
            BlockState state = getBlockStateFast(chunk, BlockPos.getX(posLong), BlockPos.getY(posLong), BlockPos.getZ(posLong));
            if (state == null || state.isAir()) {
                it.remove();
                continue;
            }
            VoxelSolidMaskCache.Entry solidEntry = VoxelSolidMaskCache.get(state);
            entry.getValue().recomputeCarvedSolidCount(solidEntry.mask);
            entry.getValue().updateEffectiveHalfMask(solidEntry, halfThreshold);
            if (entry.getValue().effectiveHalfMask >= 0) {
                reducedCollisionHalfMasks.put(posLong, entry.getValue().effectiveHalfMask);
            }
        }
        if (chunkDamage.entries.isEmpty()) {
            chunkDamages.remove(chunkKey);
            return;
        }
        totalDamagedBlocks += chunkDamage.entries.size();

        int recoveryTicks = VoxelDamageSettings.recoveryDelayTicks();
        if (recoveryTicks > 0) {
            long now = level.getGameTime();
            for (BlockVoxelDamage dmg : chunkDamage.entries.values()) {
                if (dmg.recoverAtGameTime <= 0L) {
                    dmg.recoverAtGameTime = now + recoveryTicks;
                }
            }
        }
        long earliest = chunkDamage.recomputeEarliestRecoverAt();
        if (recoveryTicks > 0 && earliest != Long.MAX_VALUE) {
            activeRecoveryChunks.add(chunk);
        }
    }

    /**
     * 区块卸载时扣减全局受损方块计数、清理并发半格碰撞索引并移出活跃恢复集合（仅主线程调用）。
     * 若该区块带有脏标记，会将其损伤记录短暂移交 {@code unloadedPendingSave} 以供紧随其后的
     * {@code ChunkDataEvent.Save} 无损写盘。
     *
     * @param chunk 即将卸载的区块
     */
    public void onChunkUnloaded(@NotNull LevelChunk chunk) {
        long chunkKey = chunk.getPos().toLong();
        pendingLoadedChunks.remove(chunkKey);
        ChunkVoxelDamage removed = chunkDamages.remove(chunkKey);
        if (removed != null) {
            int count = removed.entries.size();
            if (count > 0) {
                totalDamagedBlocks = Math.max(0, totalDamagedBlocks - count);
                if (!reducedCollisionHalfMasks.isEmpty()) {
                    ObjectIterator<Long2ObjectMap.Entry<BlockVoxelDamage>> it = removed.entries.long2ObjectEntrySet().fastIterator();
                    while (it.hasNext()) {
                        Long2ObjectMap.Entry<BlockVoxelDamage> e = it.next();
                        if (e.getValue().effectiveHalfMask >= 0) {
                            reducedCollisionHalfMasks.remove(e.getLongKey());
                        }
                    }
                }
                if (chunk.isUnsaved()) {
                    unloadedPendingSave.put(chunkKey, removed);
                }
            }
        }
        activeRecoveryChunks.remove(chunk);
    }

    /**
     * 按世界时钟节拍统一推进所有到期方块的微体素恢复（仅主线程调用）：
     * <ul>
     *     <li>按 {@code gameTime % stepTicks == 0} 全世界同步节拍唤醒，同一 Section 内全部到期方块
     *         合并为单条 2 字节/块的 {@link SectionVoxelOpsPayload.Op.RecoverGrow} 原语发送，消除零散小包包头与高频重烘；</li>
     *     <li>借助 {@link ChunkVoxelDamage#earliestRecoverAt} 在区块级别做 O(1) 快跳过，未到期区块无需扫描内部 {@code entries}；</li>
     *     <li>当恢复将导致 2×2×2 半格碰撞升级（空象限重新变实心）且该格内存在非旁观实体时，
     *         自动顺延本块至下一节拍，防止把玩家或载具卡进方块内。</li>
     * </ul>
     */
    public void tickRecovery() {
        if (activeRecoveryChunks.isEmpty()) return;
        VoxelDamageSettings.Snapshot settings = VoxelDamageSettings.current();
        if (settings.recoveryDelayTicks() <= 0) return;

        int stepTicks = settings.recoveryStepTicks();
        long cadence = stepTicks > 0 ? stepTicks : 20L;
        long now = level.getGameTime();
        if (now % cadence != 0L) return;

        float halfThreshold = settings.halfVoxelCollisionThreshold();

        record DueBlock(long posLong, short localIdx, BlockVoxelDamage damage) {}

        Iterator<LevelChunk> chunkIt = activeRecoveryChunks.iterator();
        while (chunkIt.hasNext()) {
            LevelChunk chunk = chunkIt.next();
            long chunkKey = chunk.getPos().toLong();
            ChunkVoxelDamage chunkDamage = chunkDamages.get(chunkKey);
            if (chunkDamage == null) {
                chunkIt.remove();
                continue;
            }
            if (chunkDamage.entries.isEmpty() || chunkDamage.earliestRecoverAt == Long.MAX_VALUE) {
                chunkDamage.earliestRecoverAt = Long.MAX_VALUE;
                if (chunkDamage.entries.isEmpty()) chunkDamages.remove(chunkKey);
                chunkIt.remove();
                continue;
            }
            // O(1) 快速跳过：整块区块最早到期时刻尚未到达，避免扫描 entries
            if (now < chunkDamage.earliestRecoverAt) {
                continue;
            }

            // 按 Section 收集本节拍到期的全部受损方块
            Long2ObjectOpenHashMap<ArrayList<DueBlock>> dueBySection = null;
            ObjectIterator<Long2ObjectMap.Entry<BlockVoxelDamage>> it = chunkDamage.entries.long2ObjectEntrySet().fastIterator();
            while (it.hasNext()) {
                Long2ObjectMap.Entry<BlockVoxelDamage> entry = it.next();
                BlockVoxelDamage dmg = entry.getValue();
                long recoverAt = dmg.recoverAtGameTime;
                if (recoverAt > 0L && recoverAt <= now) {
                    long posLong = entry.getLongKey();
                    int bx = BlockPos.getX(posLong);
                    int by = BlockPos.getY(posLong);
                    int bz = BlockPos.getZ(posLong);
                    long secLong = SectionPos.asLong(bx >> 4, by >> 4, bz >> 4);
                    short localIdx = (short) VoxelBitMath.sectionLocalIndex(bx & 15, by & 15, bz & 15);
                    if (dueBySection == null) dueBySection = new Long2ObjectOpenHashMap<>();
                    dueBySection.computeIfAbsent(secLong, k -> new ArrayList<>(8))
                        .add(new DueBlock(posLong, localIdx, dmg));
                }
            }

            if (dueBySection == null) {
                if (chunkDamage.recomputeEarliestRecoverAt() == Long.MAX_VALUE) {
                    chunkIt.remove();
                }
                continue;
            }

            boolean chunkChanged = false;
            boolean anyDeferred = false;
            ObjectIterator<Long2ObjectMap.Entry<ArrayList<DueBlock>>> secIt = dueBySection.long2ObjectEntrySet().fastIterator();
            while (secIt.hasNext()) {
                Long2ObjectMap.Entry<ArrayList<DueBlock>> secEntry = secIt.next();
                long secLong = secEntry.getLongKey();
                SectionPos secPos = SectionPos.of(secLong);
                ArrayList<DueBlock> dueList = secEntry.getValue();
                dueList.sort(Comparator.comparingInt(b -> b.localIdx & 0xFFF));

                ArrayList<Short> grownIndices = stepTicks > 0 ? new ArrayList<>(dueList.size()) : null;
                ArrayList<Short> clearedIndices = stepTicks <= 0 ? new ArrayList<>(dueList.size()) : null;

                for (DueBlock due : dueList) {
                    BlockPos pos = BlockPos.of(due.posLong);
                    BlockVoxelDamage dmg = due.damage;
                    BlockState state = getBlockStateFast(chunk, pos.getX(), pos.getY(), pos.getZ());
                    if (state == null || state.isAir()) {
                        if (chunkDamage.entries.remove(due.posLong) != null) {
                            totalDamagedBlocks = Math.max(0, totalDamagedBlocks - 1);
                            if (dmg.effectiveHalfMask >= 0) {
                                reducedCollisionHalfMasks.remove(due.posLong);
                                notifyServerCollisionChanged(secPos);
                                level.getLightEngine().checkBlock(pos);
                            }
                            notifyServerDamageChanged(secPos);
                            enqueueClientClear(pos);
                            chunkChanged = true;
                        }
                        continue;
                    }

                    VoxelSolidMaskCache.Entry solidEntry = VoxelSolidMaskCache.get(state);

                    if (stepTicks <= 0) {
                        // 一次性清零模式：若碰撞将升级且格内有实体，顺延至下一节拍
                        if (dmg.effectiveHalfMask >= 0 && hasBlockingEntity(pos)) {
                            dmg.recoverAtGameTime = now + cadence;
                            anyDeferred = true;
                            continue;
                        }
                        if (chunkDamage.entries.remove(due.posLong) != null) {
                            totalDamagedBlocks = Math.max(0, totalDamagedBlocks - 1);
                            notifyServerDamageChanged(secPos);
                            if (dmg.effectiveHalfMask >= 0) {
                                reducedCollisionHalfMasks.remove(due.posLong);
                                notifyServerCollisionChanged(secPos);
                                level.getLightEngine().checkBlock(pos);
                            }
                            clearedIndices.add(due.localIdx);
                            chunkChanged = true;
                        }
                        continue;
                    }

                    // 渐进向心生长 1 步（双端确定性一致）
                    VoxelRecoveryGrower.GrowResult growRes = VoxelRecoveryGrower.computeGrow(
                        solidEntry.mask,
                        dmg.carvedMask,
                        dirIdx -> getNeighborRemainingSolid(
                            pos.getX() + PRUNE_DX[dirIdx],
                            pos.getY() + PRUNE_DY[dirIdx],
                            pos.getZ() + PRUNE_DZ[dirIdx]
                        ),
                        1
                    );

                    int oldHalfMask = dmg.effectiveHalfMask;
                    int nextHalfMask = growRes.fullyHealed()
                        ? VoxelHalfCollision.UNCHANGED
                        : VoxelHalfCollision.computeEffectiveHalfMask(solidEntry, growRes.nextHoles(), halfThreshold);

                    // 防实体卡墙护栏：碰撞象限扩增且该格被实体占用时，顺延本块到下一节拍
                    if (wouldExpandCollision(solidEntry.origHalfMask, oldHalfMask, nextHalfMask) && hasBlockingEntity(pos)) {
                        dmg.recoverAtGameTime = now + stepTicks;
                        anyDeferred = true;
                        continue;
                    }

                    if (growRes.fullyHealed()) {
                        if (chunkDamage.entries.remove(due.posLong) != null) {
                            totalDamagedBlocks = Math.max(0, totalDamagedBlocks - 1);
                        }
                        notifyServerDamageChanged(secPos);
                        if (oldHalfMask >= 0) {
                            reducedCollisionHalfMasks.remove(due.posLong);
                            notifyServerCollisionChanged(secPos);
                            level.getLightEngine().checkBlock(pos);
                        }
                    } else {
                        System.arraycopy(growRes.nextHoles(), 0, dmg.carvedMask, 0, VoxelBitMath.WORD_COUNT);
                        dmg.recomputeCarvedSolidCount(solidEntry.mask);
                        dmg.scorchLevel = VoxelRecoveryGrower.decayScorchLevel(dmg.scorchLevel, 1);
                        dmg.version++;
                        dmg.recoverAtGameTime = now + stepTicks;
                        notifyServerDamageChanged(secPos);
                        if (nextHalfMask != oldHalfMask) {
                            dmg.effectiveHalfMask = nextHalfMask;
                            if (nextHalfMask >= 0) {
                                reducedCollisionHalfMasks.put(due.posLong, nextHalfMask);
                            } else {
                                reducedCollisionHalfMasks.remove(due.posLong);
                            }
                            notifyServerCollisionChanged(secPos);
                            level.getLightEngine().checkBlock(pos);
                        }
                    }
                    grownIndices.add(due.localIdx);
                    chunkChanged = true;
                }

                if (grownIndices != null && !grownIndices.isEmpty()) {
                    enqueueClientOp(secLong, new SectionVoxelOpsPayload.Op.RecoverGrow(toShortArray(grownIndices), (byte) 1));
                }
                if (clearedIndices != null && !clearedIndices.isEmpty()) {
                    enqueueClientOp(secLong, new SectionVoxelOpsPayload.Op.ClearBlocks(toShortArray(clearedIndices)));
                }
            }

            if (chunkChanged) {
                chunk.setUnsaved(true);
            }
            if (chunkChanged || anyDeferred) {
                long nextEarliest = chunkDamage.recomputeEarliestRecoverAt();
                if (chunkDamage.entries.isEmpty() || nextEarliest == Long.MAX_VALUE) {
                    chunkIt.remove();
                }
            } else if (chunkDamage.entries.isEmpty()) {
                chunkDamage.earliestRecoverAt = Long.MAX_VALUE;
                chunkIt.remove();
            }
        }
    }

    private static boolean wouldExpandCollision(int origHalfMask, int oldEffectiveMask, int nextEffectiveMask) {
        if (oldEffectiveMask == nextEffectiveMask || origHalfMask == VoxelSolidMaskCache.HALF_VOXEL_NONE) return false;
        int oldBits = oldEffectiveMask < 0 ? origHalfMask : oldEffectiveMask;
        int nextBits = nextEffectiveMask < 0 ? origHalfMask : nextEffectiveMask;
        return (nextBits & ~oldBits) != 0;
    }

    private boolean hasBlockingEntity(BlockPos pos) {
        AABB box = new AABB(pos);
        VoxelSpaceProvider.ChunkTransform transform = VoxelSpaceRegistry.resolveChunk(level, pos.getX() >> 4, pos.getZ() >> 4);
        if (transform != null) {
            box = VoxelSpaceRegistry.toWorldBoundsSafe(transform, box);
        }
        return !level.getEntities((Entity) null, box, e -> !e.isSpectator() && e.isAlive()).isEmpty();
    }

    // ==================== 内部实现 ====================

    /**
     * 服务端主线程将球形雕刻限定在一格内。
     * @param pos 方块坐标，可传入可变游标
     * @param center 球心世界坐标，单位为格
     * @param radius 量化后的半径，单位为格
     * @param profile 切面及视觉参数
     * @param settings 本批服务端设置
     * @param remnants 接收带残量的坍塌位置
     * @return 本次削除量，坍塌时取负，无变化为零
     */
    private int carveSphereSingleBlock(
        BlockPos pos, Vec3 center, float radius, VoxelCarveProfile profile,
        VoxelDamageSettings.Snapshot settings, Set<BlockPos> remnants
    ) {
        LevelChunk chunk = getLoadedChunk(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) return 0;
        BlockState state = getBlockStateFast(chunk, pos.getX(), pos.getY(), pos.getZ());
        if (state == null || !isBlockCarvable(level, pos, state)) return 0;

        VoxelSolidMaskCache.Entry solidEntry = VoxelSolidMaskCache.get(state);
        BlockVoxelDamage existing = getExistingDamage(chunk, pos.asLong());
        long[] delta = VoxelCarveMath.computeSphereDelta(
            pos, solidEntry.mask, existing != null ? existing.carvedMask : null, null, center, radius, profile
        );
        if (delta == null) return 0;
        return applyDeltaToBlock(chunk, pos.immutable(), state, delta, settings, remnants, profile.quantizedScorch());
    }

    /**
     * 服务端主线程将变径通道的雕刻限定在一格内。
     * @param pos 方块坐标，可传入可变游标
     * @param start 通道起点的世界坐标，单位为格
     * @param end 通道终点的世界坐标，单位为格
     * @param startRadius 起点半径，单位为格
     * @param endRadius 终点半径，单位为格
     * @param profile 切面及视觉参数
     * @param settings 本批服务端设置
     * @param remnants 接收带残量的坍塌位置
     * @return 本次削除量，坍塌时取负，无变化为零
     */
    private int carveConeSingleBlock(
        BlockPos pos, Vec3 start, Vec3 end, float startRadius, float endRadius, VoxelCarveProfile profile,
        VoxelDamageSettings.Snapshot settings, Set<BlockPos> remnants
    ) {
        LevelChunk chunk = getLoadedChunk(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) return 0;
        BlockState state = getBlockStateFast(chunk, pos.getX(), pos.getY(), pos.getZ());
        if (state == null || !isBlockCarvable(level, pos, state)) return 0;

        VoxelSolidMaskCache.Entry solidEntry = VoxelSolidMaskCache.get(state);
        BlockVoxelDamage existing = getExistingDamage(chunk, pos.asLong());
        long[] delta = VoxelCarveMath.computeConeDelta(
            pos, solidEntry.mask, existing != null ? existing.carvedMask : null, null, start, end, startRadius, endRadius, profile
        );
        if (delta == null) return 0;
        return applyDeltaToBlock(chunk, pos.immutable(), state, delta, settings, remnants, profile.quantizedScorch());
    }

    /**
     * 服务端主线程合并本次削除并决定整格终态。
     * @param chunk 已加载的目标区块
     * @param pos 方块世界坐标
     * @param state 计算增量时的方块状态
     * @param deltaMask 本次挖除位图
     * @param settings 战损设置
     * @param remnants 记录可重放的残量坍塌格，空值表示只同步快照
     * @param scorchLevel 焦黑强度，范围 0 至 15
     * @return 本次削除数，坍塌时取负，无变化为零
     */
    private int applyDeltaToBlock(
        LevelChunk chunk, BlockPos pos, BlockState state, long[] deltaMask,
        VoxelDamageSettings.Snapshot settings, @Nullable Set<BlockPos> remnants, int scorchLevel
    ) {
        VoxelSolidMaskCache.Entry solidEntry = VoxelSolidMaskCache.get(state);
        if (solidEntry.solidCount <= 0) return 0;

        long chunkKey = chunk.getPos().toLong();
        ChunkVoxelDamage chunkDamage = chunkDamages.get(chunkKey);
        if (chunkDamage == null) {
            chunkDamage = new ChunkVoxelDamage();
            chunkDamages.put(chunkKey, chunkDamage);
        }
        long posKey = pos.asLong();
        BlockVoxelDamage blockDamage = chunkDamage.entries.get(posKey);
        boolean newlyInserted = false;
        if (blockDamage == null) {
            if (chunkDamage.entries.size() >= settings.maxDamagedBlocksPerChunk()) {
                return 0;
            }
            blockDamage = new BlockVoxelDamage();
            chunkDamage.entries.put(posKey, blockDamage);
            totalDamagedBlocks++;
            newlyInserted = true;
        }

        int newlyCarved = blockDamage.mergeCarvedMask(deltaMask, solidEntry.mask);
        if (newlyCarved <= 0) {
            if (blockDamage.isEmpty()) {
                chunkDamage.entries.remove(posKey);
                if (newlyInserted) totalDamagedBlocks = Math.max(0, totalDamagedBlocks - 1);
                if (chunkDamage.entries.isEmpty()) chunkDamages.remove(chunkKey);
            }
            return 0;
        }
        if (scorchLevel > 0) {
            blockDamage.mergeScorchLevel(scorchLevel);
        }

        int remaining = Math.max(0, solidEntry.solidCount - blockDamage.carvedSolidCount);
        float remainingRatio = (float) remaining / (float) solidEntry.solidCount;
        SectionPos secPos = SectionPos.of(pos);

        if (remaining == 0 || remainingRatio <= settings.collapseRemainingRatio()) {
            BlockVoxelDamage removed = chunkDamage.entries.remove(posKey);
            if (removed != null) {
                totalDamagedBlocks = Math.max(0, totalDamagedBlocks - 1);
                if (removed.effectiveHalfMask >= 0) {
                    reducedCollisionHalfMasks.remove(posKey);
                }
                if (chunkDamage.entries.isEmpty()) {
                    chunkDamage.earliestRecoverAt = Long.MAX_VALUE;
                    chunkDamages.remove(chunkKey);
                    activeRecoveryChunks.remove(chunk);
                } else if (removed.recoverAtGameTime > 0L && removed.recoverAtGameTime == chunkDamage.earliestRecoverAt) {
                    if (chunkDamage.recomputeEarliestRecoverAt() == Long.MAX_VALUE) {
                        activeRecoveryChunks.remove(chunk);
                    }
                }
            }
            chunk.setUnsaved(true);
            notifyServerDamageChanged(secPos);
            if (remaining == 0) {
                enqueueClientOp(secPos.asLong(), new SectionVoxelOpsPayload.Op.ClearBlocks(new short[]{targetIndex(pos, true)}));
            } else if (remnants != null) {
                remnants.add(pos.immutable());
            } else {
                enqueueClientClear(pos);
            }
            if (settings.dropItemsOnCollapse()) {
                level.destroyBlock(pos, true);
            } else {
                level.removeBlock(pos, false);
            }
            return -newlyCarved;
        }

        if (settings.recoveryDelayTicks() > 0) {
            long prevRecoverAt = blockDamage.recoverAtGameTime;
            long nextRecoverAt = level.getGameTime() + settings.recoveryDelayTicks();
            blockDamage.recoverAtGameTime = nextRecoverAt;
            if (prevRecoverAt > 0L && prevRecoverAt == chunkDamage.earliestRecoverAt) {
                chunkDamage.recomputeEarliestRecoverAt();
            } else {
                chunkDamage.noteRecoverAt(nextRecoverAt);
            }
            activeRecoveryChunks.add(chunk);
        }

        if (blockDamage.updateEffectiveHalfMask(solidEntry, settings.halfVoxelCollisionThreshold())) {
            int newMask = blockDamage.effectiveHalfMask;
            if (newMask >= 0) {
                reducedCollisionHalfMasks.put(posKey, newMask);
            } else {
                reducedCollisionHalfMasks.remove(posKey);
            }
            notifyServerCollisionChanged(secPos);
            level.getLightEngine().checkBlock(pos);
        }

        chunk.setUnsaved(true);
        if (remnants == null) {
            markDirtyBlock(pos);
        } else {
            notifyServerDamageChanged(secPos);
        }
        return newlyCarved;
    }

    /**
     * 服务端主线程编码区段内的位置及终态。
     * @param pos 目标世界坐标
     * @param collapse 是否在本次操作中坍塌
     * @return 位置占低 12 位的操作目标
     */
    private static short targetIndex(BlockPos pos, boolean collapse) {
        int id = VoxelBitMath.sectionLocalIndex(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
        return (short) (id | (collapse ? COLLAPSE : 0));
    }

    /**
     * 服务端主线程还原操作目标的世界坐标。
     * @param sec 所属区段
     * @param id 含终态标记的区段内索引
     * @return 以格为单位的绝对坐标
     */
    private static BlockPos targetPos(SectionPos sec, int id) {
        return new BlockPos(sec.minBlockX() + (id & 15), sec.minBlockY() + ((id >>> 4) & 15),
            sec.minBlockZ() + ((id >>> 8) & 15));
    }

    private record PruneBatchResult(
        int extraPruned,
        int extraCollapsed,
        Map<BlockPos, VoxelPruneSupport> support,
        List<BlockPos> collapsedPositions
    ) {
        private static final PruneBatchResult EMPTY = new PruneBatchResult(0, 0, Map.of(), List.of());

        /**
         * 服务端主线程按封包次序提取剪枝支撑。
         * @param section 区段坐标
         * @param indices 带终态位的区段内目标
         * @return 与目标一一对应的支撑，未剪枝的目标对应空值
         */
        VoxelPruneSupport[] forSection(long section, short[] indices) {
            VoxelPruneSupport[] result = new VoxelPruneSupport[indices.length];
            if (!support.isEmpty()) {
                SectionPos sec = SectionPos.of(section);
                for (int i = 0; i < indices.length; i++) {
                    BlockPos pos = targetPos(sec, indices[i]);
                    result[i] = support.get(pos);
                }
            }
            return result;
        }
    }

    private void enqueueSurfaceMarksForVoids(Collection<BlockPos> voids, Vec3 origin, byte styleByte) {
        if (voids.isEmpty() || styleByte == 0) return;
        LongOpenHashSet voidLongs = new LongOpenHashSet(voids.size() * 2);
        for (BlockPos pos : voids) {
            voidLongs.add(pos.asLong());
        }
        Direction[] dirs = Direction.values();
        Long2IntOpenHashMap markFaces = new Long2IntOpenHashMap();
        for (BlockPos v : voids) {
            int vx = v.getX(), vy = v.getY(), vz = v.getZ();
            for (Direction dir : dirs) {
                int nx = vx + dir.getStepX();
                int ny = vy + dir.getStepY();
                int nz = vz + dir.getStepZ();
                long nKey = BlockPos.asLong(nx, ny, nz);
                if (voidLongs.contains(nKey)) continue;
                LevelChunk chunk = getLoadedChunk(nx >> 4, nz >> 4);
                if (chunk == null) continue;
                BlockState state = getBlockStateFast(chunk, nx, ny, nz);
                if (state == null || state.isAir() || state.getRenderShape() != RenderShape.MODEL) continue;
                if (isColdSurfaceBlock(state) || VoxelSolidMaskCache.getSolidCount(state) <= 0) continue;
                int bit = 1 << dir.getOpposite().get3DDataValue();
                markFaces.put(nKey, markFaces.get(nKey) | bit);
            }
        }
        if (markFaces.isEmpty()) return;

        record MarkEntry(short localIdx, byte faceMask) {}
        Long2ObjectOpenHashMap<ArrayList<MarkEntry>> bySection = new Long2ObjectOpenHashMap<>();
        ObjectIterator<Long2IntMap.Entry> it = markFaces.long2IntEntrySet().fastIterator();
        while (it.hasNext()) {
            Long2IntMap.Entry entry = it.next();
            long posLong = entry.getLongKey();
            int bx = BlockPos.getX(posLong);
            int by = BlockPos.getY(posLong);
            int bz = BlockPos.getZ(posLong);
            long secLong = SectionPos.asLong(bx >> 4, by >> 4, bz >> 4);
            short localIdx = (short) VoxelBitMath.sectionLocalIndex(bx & 15, by & 15, bz & 15);
            bySection.computeIfAbsent(secLong, k -> new ArrayList<>(8))
                .add(new MarkEntry(localIdx, (byte) entry.getIntValue()));
        }
        ObjectIterator<Long2ObjectMap.Entry<ArrayList<MarkEntry>>> secIt = bySection.long2ObjectEntrySet().fastIterator();
        while (secIt.hasNext()) {
            Long2ObjectMap.Entry<ArrayList<MarkEntry>> e = secIt.next();
            ArrayList<MarkEntry> list = e.getValue();
            list.sort(Comparator.comparingInt(m -> m.localIdx & 0xFFF));
            int n = list.size();
            short[] indices = new short[n];
            byte[] masks = new byte[n];
            for (int i = 0; i < n; i++) {
                indices[i] = list.get(i).localIdx;
                masks[i] = list.get(i).faceMask;
            }
            enqueueClientOp(
                e.getLongKey(),
                new SectionVoxelOpsPayload.Op.SurfaceMark(origin.x, origin.y, origin.z, indices, masks, styleByte)
            );
        }
    }

    /** 排除冰雪与树叶等不会产生红热或焦痕的冷材质表面。 */
    public static boolean isColdSurfaceBlock(@NotNull BlockState state) {
        return state.is(BlockTags.ICE) || state.is(BlockTags.SNOW) || state.is(BlockTags.LEAVES);
    }

    /**
     * 服务端主线程统一采样直接雕刻后的六邻域，采样结束后提交悬空剪枝。
     * @param positions 本次直接雕刻后尚存的目标
     * @param settings 当前战损设置
     * @param remnants 接收剪枝导致的残量坍塌格
     * @param assumeEmpty 调用方负责整格清空的虚拟空腔
     * @return 额外削除量、坍塌位置及重放所需支撑信息
     */
    private PruneBatchResult pruneFloatingBatch(List<BlockPos> positions, VoxelDamageSettings.Snapshot settings,
                                                Set<BlockPos> remnants, Set<BlockPos> assumeEmpty) {
        if (positions.isEmpty()) return PruneBatchResult.EMPTY;
        record Pending(BlockPos pos, LevelChunk chunk, BlockState state, BlockVoxelDamage damage,
                       long[] delta, VoxelPruneSupport support) {}
        List<Pending> pending = new ArrayList<>();
        for (BlockPos pos : positions) {
            LevelChunk chunk = getLoadedChunk(pos.getX() >> 4, pos.getZ() >> 4);
            if (chunk == null) continue;
            BlockVoxelDamage damage = getExistingDamage(chunk, pos.asLong());
            if (damage == null) continue;
            BlockState state = getBlockStateFast(chunk, pos.getX(), pos.getY(), pos.getZ());
            if (state == null) continue;
            long[] solid = VoxelSolidMaskCache.getMask(state);
            long[][] neighbors = new long[6][];
            for (int dir = 0; dir < 6; dir++) {
                int nx = pos.getX() + PRUNE_DX[dir], ny = pos.getY() + PRUNE_DY[dir], nz = pos.getZ() + PRUNE_DZ[dir];
                if (!assumeEmpty.isEmpty() && assumeEmpty.contains(new BlockPos(nx, ny, nz))) continue;
                neighbors[dir] = getNeighborRemainingSolid(nx, ny, nz, VoxelBitMath.FULL_BLOCK_MASK);
            }
            long[] extra = VoxelFloatingPruner.computePruneDelta(solid, damage.carvedMask, dir -> neighbors[dir]);
            if (extra == null) continue;
            VoxelPruneSupport support = VoxelPruneSupport.capture(solid, damage.carvedMask, neighbors, extra);
            pending.add(new Pending(pos, chunk, state, damage, extra, support));
        }
        if (pending.isEmpty()) return PruneBatchResult.EMPTY;
        int pruned = 0, collapsed = 0;
        Map<BlockPos, VoxelPruneSupport> supports = new HashMap<>();
        List<BlockPos> collapsedPositions = new ArrayList<>();
        for (Pending edit : pending) {
            if (getExistingDamage(edit.chunk, edit.pos.asLong()) != edit.damage) continue;
            int outcome = applyDeltaToBlock(edit.chunk, edit.pos, edit.state, edit.delta, settings, remnants, 0);
            pruned += Math.abs(outcome);
            if (outcome < 0) {
                collapsed++;
                collapsedPositions.add(edit.pos);
            }
            if (outcome > 0 || remnants.contains(edit.pos)) supports.put(edit.pos, edit.support);
        }
        return new PruneBatchResult(pruned, collapsed, supports, collapsedPositions);
    }

    private @Nullable long[] getNeighborRemainingSolid(int nx, int ny, int nz) {
        return getNeighborRemainingSolid(nx, ny, nz, null);
    }

    private @Nullable long[] getNeighborRemainingSolid(int nx, int ny, int nz, long @Nullable [] unknown) {
        LevelChunk chunk = getLoadedChunk(nx >> 4, nz >> 4);
        if (chunk == null) return unknown;
        BlockState state = getBlockStateFast(chunk, nx, ny, nz);
        if (state == null) return null;
        VoxelSolidMaskCache.Entry solidEntry = VoxelSolidMaskCache.get(state);
        if (solidEntry.solidCount <= 0) return null;
        BlockVoxelDamage dmg = getExistingDamage(chunk, BlockPos.asLong(nx, ny, nz));
        if (dmg == null) {
            return solidEntry.isFullCube ? VoxelBitMath.FULL_BLOCK_MASK : solidEntry.mask;
        }
        long[] orig = solidEntry.mask;
        long[] holes = dmg.carvedMask;
        long[] rem = new long[VoxelBitMath.WORD_COUNT];
        boolean any = false;
        for (int w = 0; w < VoxelBitMath.WORD_COUNT; w++) {
            long v = orig[w] & ~holes[w];
            rem[w] = v;
            if (v != 0L) any = true;
        }
        return any ? rem : null;
    }

    private void enqueueClientOp(long secLong, SectionVoxelOpsPayload.Op op) {
        pendingOpsForClient.computeIfAbsent(secLong, k -> new ArrayList<>(4)).add(op);
    }

    private void enqueueClientClear(BlockPos pos) {
        long secLong = SectionPos.asLong(pos);
        short localIdx = (short) VoxelBitMath.sectionLocalIndex(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
        enqueueClientOp(secLong, new SectionVoxelOpsPayload.Op.ClearBlocks(new short[]{localIdx}));
    }

    private List<SectionVoxelOpsPayload.Op> coalesceClearOps(List<SectionVoxelOpsPayload.Op> ops) {
        if (ops.size() <= 1) return ops;
        ArrayList<SectionVoxelOpsPayload.Op> out = new ArrayList<>(ops.size());
        ArrayList<Short> pendingClears = null;
        for (SectionVoxelOpsPayload.Op op : ops) {
            if (op instanceof SectionVoxelOpsPayload.Op.ClearBlocks cb) {
                if (pendingClears == null) pendingClears = new ArrayList<>(4);
                for (short idx : cb.localIndices()) {
                    pendingClears.add(idx);
                    if (pendingClears.size() == VoxelBitMath.VOXEL_COUNT) {
                        out.add(new SectionVoxelOpsPayload.Op.ClearBlocks(toShortArray(pendingClears)));
                        pendingClears.clear();
                    }
                }
            } else {
                if (pendingClears != null && !pendingClears.isEmpty()) {
                    out.add(new SectionVoxelOpsPayload.Op.ClearBlocks(toShortArray(pendingClears)));
                    pendingClears = null;
                }
                out.add(op);
            }
        }
        if (pendingClears != null && !pendingClears.isEmpty()) {
            out.add(new SectionVoxelOpsPayload.Op.ClearBlocks(toShortArray(pendingClears)));
        }
        return out;
    }

    private static short[] toShortArray(List<Short> list) {
        short[] arr = new short[list.size()];
        for (int i = 0; i < list.size(); i++) arr[i] = list.get(i);
        return arr;
    }

    private @Nullable BlockVoxelDamage getExistingDamage(LevelChunk chunk, long posKey) {
        ChunkVoxelDamage chunkDamage = chunkDamages.get(chunk.getPos().toLong());
        return chunkDamage != null ? chunkDamage.entries.get(posKey) : null;
    }

    private void markDirtyBlock(BlockPos pos) {
        long secLong = SectionPos.asLong(pos);
        notifyServerDamageChanged(SectionPos.of(secLong));
        dirtyBlocksForClient.computeIfAbsent(secLong, k -> new LongOpenHashSet()).add(pos.asLong());
    }

    private void notifyServerDamageChanged(SectionPos secPos) {
        if (LISTENERS.isEmpty()) return;
        for (VoxelDamageListener listener : LISTENERS) {
            listener.onServerSectionDamageChanged(level, secPos);
        }
    }

    private void notifyServerCollisionChanged(SectionPos secPos) {
        if (LISTENERS.isEmpty()) return;
        for (VoxelDamageListener listener : LISTENERS) {
            listener.onServerSectionCollisionChanged(level, secPos);
        }
    }

    /**
     * 非阻塞获取已加载区块（绝不触发同步区块加载或跨线程回派主线程，避免世界生成线程 ABBA 死锁）。
     *
     * @param chunkX 区块 X 坐标
     * @param chunkZ 区块 Z 坐标
     * @return 已加载的 {@link LevelChunk}，未加载时返回 {@code null}
     */
    @Nullable LevelChunk getLoadedChunk(int chunkX, int chunkZ) {
        // 非阻塞 getChunkNow：绝不跨线程回派主线程或进入 managedBlock，避免世界生成线程 ABBA 死锁
        return level.getChunkSource().getChunkNow(chunkX, chunkZ);
    }

    /**
     * 直接从已加载区块的对应 Section 快速读取非空气 {@link BlockState}（跳过常规坐标越界包装）。
     *
     * @param chunk 目标区块
     * @param bx    方块世界 X 坐标
     * @param by    方块世界 Y 坐标
     * @param bz    方块世界 Z 坐标
     * @return 非空气方块状态；超出建筑高度、整段全空或该格为空气时返回 {@code null}
     */
    @Nullable BlockState getBlockStateFast(LevelChunk chunk, int bx, int by, int bz) {
        if (by < level.getMinBuildHeight() || by >= level.getMaxBuildHeight()) return null;
        int sectionIndex = chunk.getSectionIndex(by);
        if (sectionIndex < 0 || sectionIndex >= chunk.getSectionsCount()) return null;
        LevelChunkSection section = chunk.getSection(sectionIndex);
        if (section == null || section.hasOnlyAir()) return null;
        BlockState state = section.getBlockState(bx & 15, by & 15, bz & 15);
        return state.isAir() ? null : state;
    }

    private static final class MainThreadVoxelBlockProvider implements VoxelBlockProvider {
        private final LevelVoxelDamageManager manager;
        private int cachedChunkX = Integer.MIN_VALUE;
        private int cachedChunkZ = Integer.MIN_VALUE;
        private @Nullable LevelChunk cachedChunk;
        private @Nullable ChunkVoxelDamage cachedChunkDamage;

        MainThreadVoxelBlockProvider(LevelVoxelDamageManager manager) {
            this.manager = manager;
        }

        void reset() {
            cachedChunkX = Integer.MIN_VALUE;
            cachedChunkZ = Integer.MIN_VALUE;
            cachedChunk = null;
            cachedChunkDamage = null;
        }

        private @Nullable LevelChunk resolveChunk(int bx, int bz) {
            int cx = bx >> 4;
            int cz = bz >> 4;
            if (cx != cachedChunkX || cz != cachedChunkZ) {
                cachedChunkX = cx;
                cachedChunkZ = cz;
                LevelChunk chunk = manager.getLoadedChunk(cx, cz);
                cachedChunk = chunk;
                cachedChunkDamage = chunk != null ? manager.chunkDamages.get(ChunkPos.asLong(cx, cz)) : null;
            }
            return cachedChunk;
        }

        @Override
        public @Nullable BlockState getSolidBlockState(int bx, int by, int bz) {
            LevelChunk chunk = resolveChunk(bx, bz);
            if (chunk == null) return null;
            BlockState state = manager.getBlockStateFast(chunk, bx, by, bz);
            if (state == null) return null;
            return VoxelSolidMaskCache.getSolidCount(state) > 0 ? state : null;
        }

        @Override
        public long @NotNull [] getOriginalSolidMask(@NotNull BlockState state) {
            return VoxelSolidMaskCache.getMask(state);
        }

        @Override
        public boolean isFullSolidCube(@NotNull BlockState state) {
            return VoxelSolidMaskCache.isFullCube(state);
        }

        @Override
        public boolean hasHoleDamage(int bx, int by, int bz) {
            resolveChunk(bx, bz);
            ChunkVoxelDamage dmg = cachedChunkDamage;
            return dmg != null && dmg.entries.containsKey(BlockPos.asLong(bx, by, bz));
        }

        @Override
        public boolean isHoleBitSet(int bx, int by, int bz, int localIndex) {
            resolveChunk(bx, bz);
            ChunkVoxelDamage dmg = cachedChunkDamage;
            if (dmg == null) return false;
            BlockVoxelDamage blockDmg = dmg.entries.get(BlockPos.asLong(bx, by, bz));
            return blockDmg != null && VoxelBitMath.isBitSet(blockDmg.carvedMask, localIndex);
        }
    }
}
