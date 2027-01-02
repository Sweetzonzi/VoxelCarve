package io.github.sweetzonzi.voxel_carve.client;

import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile;
import io.github.sweetzonzi.voxel_carve.api.VoxelSpaceProvider;
import io.github.sweetzonzi.voxel_carve.client.physicsmod.DebrisHeat;
import io.github.sweetzonzi.voxel_carve.client.physicsmod.PhysicsDebris;
import io.github.sweetzonzi.voxel_carve.core.LevelVoxelDamageManager;
import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelCarveMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelDamageSettings;
import io.github.sweetzonzi.voxel_carve.core.VoxelHalfCollision;
import io.github.sweetzonzi.voxel_carve.core.VoxelRecoveryGrower;
import io.github.sweetzonzi.voxel_carve.core.VoxelSolidMaskCache;
import io.github.sweetzonzi.voxel_carve.core.VoxelSpaceRegistry;
import io.github.sweetzonzi.voxel_carve.network.SectionVoxelDamagePayload;
import io.github.sweetzonzi.voxel_carve.network.SectionVoxelOpsPayload;
import io.github.sweetzonzi.voxel_carve.network.VoxelCarveReplay;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.ChunkEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModList;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * 客户端微体素损伤状态表、节流重烘焙调度器与本地碎屑/音效/红热反馈器。
 * <p>
 * 同时实现 {@link LevelVoxelDamageManager.ClientVoxelQueryBridge}，为客户端主线程查询、
 * 区块网格构建线程以及客户端射线/碰撞 Mixin 提供统一视图。
 * <p>
 * <b>线程安全契约：</b>
 * <ul>
 *     <li>写入方法（{@link #receive}、{@link #receiveOps} 与各 {@code @SubscribeEvent} 生命周期回调）
 *         <b>仅限客户端主线程</b>调用；</li>
 *     <li>只读查询方法（{@link #affectsSection}、{@link #get}、{@link #hasAnyDamage}、{@link #hasDamage}、
 *         {@link #getHoleMask}、{@link #getEffectiveHalfMask}、{@link #buildSectionCollisionHalfMasks}）
 *         基于 {@link ConcurrentHashMap} 与不可变 {@link ClientBlockDamage} 快照，<b>任意线程安全</b>
 *         （可供客户端主线程、区块异步构建线程与光照线程并发读取）。</li>
 * </ul>
 */
public final class ClientVoxelDamage implements LevelVoxelDamageManager.ClientVoxelQueryBridge {

    /** 客户端微体素损伤管理器全局单例。 */
    public static final ClientVoxelDamage INSTANCE = new ClientVoxelDamage();

    /**
     * 单个方块在客户端的不可变微体素损伤快照，发布后可被区块构建线程与渲染线程无锁读取。
     */
    public static final class ClientBlockDamage {
        /** {@code 16×16×16} 微体素空洞掩码（{@code long[64]}，位序 {@code lx + (ly << 4) + (lz << 8)}，发布后只读）。 */
        public final long[] holes;
        /** 单调递增版本号，用于 {@link VoxelDamageMeshBuilder.CacheKey} 的网格缓存命中校验。 */
        public final int version;
        /** {@code 2×2×2} 半格碰撞有效掩码（{@code 0..254}，或 {@link VoxelHalfCollision#UNCHANGED} 表示碰撞未变）。 */
        public final int effectiveHalfMask;
        /** 静态焦黑烟熏等级（范围 {@code 0..15}）。 */
        public final int scorchLevel;
        private volatile long @Nullable [] mudModelHoles;

        /**
         * 构造不可变的客户端方块损伤快照。
         *
         * @param holes             {@code long[64]} 空洞位图（调用方此后不得再修改）
         * @param version           单调递增缓存版本号
         * @param effectiveHalfMask {@code 2×2×2} 半格碰撞掩码（{@code -1} 或 {@code 0..254}）
         * @param scorchLevel       静态焦黑等级（范围 {@code 0..15}）
         */
        public ClientBlockDamage(long[] holes, int version, int effectiveHalfMask, int scorchLevel) {
            this.holes = holes;
            this.version = version;
            this.effectiveHalfMask = effectiveHalfMask;
            this.scorchLevel = scorchLevel;
        }

        /**
         * 原版泥巴的碰撞顶高为 14/16，模型顶高为 16/16。仅在烘焙网格时把孔洞投影到模型高度。
         * 顶部与底部各四层保持逐层对应，两个额外的模型层在中段均匀分配。
         * 按不可变损伤快照缓存投影，区段重建和相邻面可共享。回放、碰撞及恢复只读 holes。
         *
         * @param state 网格所属的方块状态
         * @return 只读模型孔洞，普通方块返回原始孔洞
         */
        long[] modelHoles(BlockState state) {
            if (!state.is(Blocks.MUD)) return holes;
            long[] cached = mudModelHoles;
            if (cached != null) return cached;
            long[] projected = new long[VoxelBitMath.WORD_COUNT];
            for (int y = 0; y < 16; y++) {
                int sourceY = y < 5 ? y : y < 11 ? y - 1 : y - 2;
                for (int z = 0; z < 16; z++) {
                    // 每个 long 容纳同一 Z 下四个高度的 X 行。
                    int src = VoxelBitMath.index(0, sourceY, z);
                    int dst = VoxelBitMath.index(0, y, z);
                    long row = (holes[src >>> 6] >>> (src & 63)) & 0xffffL;
                    projected[dst >>> 6] |= row << (dst & 63);
                }
            }
            mudModelHoles = projected;
            return projected;
        }
    }

    /**
     * 纯表面焦痕轻量快照（用于邻块崩毁或爆炸核心清空后新暴露的完整方块外表面；不持位图、不落盘）。
     */
    public static final class SurfaceScorch {
        /** 被熏黑的 6-bit 外表面掩码（bit {@code dir.get3DDataValue()}）。 */
        public final int faceMask;
        /** 静态焦黑等级（范围 {@code 1..15}）。 */
        public final int scorchLevel;
        /** 附着时的方块状态引用，方块被替换/破坏时自动失效。 */
        public final BlockState expectedState;
        /** 下一次按恢复节拍自然淡出的客户端 tick（永久模式为 {@link Integer#MAX_VALUE}）。 */
        public final int nextFadeTick;

        public SurfaceScorch(int faceMask, int scorchLevel, BlockState expectedState, int nextFadeTick) {
            this.faceMask = faceMask;
            this.scorchLevel = scorchLevel;
            this.expectedState = expectedState;
            this.nextFadeTick = nextFadeTick;
        }
    }

    private static final int MAX_DEBRIS_PARTICLES_PER_TICK = 28;
    private static final int MAX_SOUNDS_PER_WINDOW = 2;
    private static final int SOUND_WINDOW_TICKS = 2;
    private static final double FX_MAX_DIST_SQR = 48.0 * 48.0;

    private static final Direction[] DIRECTIONS = Direction.values();
    private static final int[] PRUNE_DX = {-1, 1, 0, 0, 0, 0};
    private static final int[] PRUNE_DY = {0, 0, -1, 1, 0, 0};
    private static final int[] PRUNE_DZ = {0, 0, 0, 0, -1, 1};

    private final ConcurrentHashMap<Long, ConcurrentHashMap<Integer, ClientBlockDamage>> sections = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ConcurrentHashMap<Integer, SurfaceScorch>> surfaceScorches = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Integer> affectedSectionCounts = new ConcurrentHashMap<>();
    /** 预计算的邻块暴露面掩码（{@code BlockPos.asLong() -> 6-bit mask}，bit {@code face.get3DDataValue()} 表示该面朝向一个受损邻块）。 */
    private final ConcurrentHashMap<Long, Integer> exposedNeighborFaces = new ConcurrentHashMap<>();
    private final LongOpenHashSet pendingDirtySections = new LongOpenHashSet();

    private final AtomicInteger versionCounter = new AtomicInteger(1);
    private int tickCounter = 0;
    private static boolean physicsDebris;
    private int debrisParticlesThisTick = 0;
    private final DebrisSpray.BlastBatch blastParticles = new DebrisSpray.BlastBatch(MAX_DEBRIS_PARTICLES_PER_TICK);
    private int soundsInWindow = 0;
    private int soundWindowTick = -100;

    private ClientVoxelDamage() {
    }

    /**
     * 客户端主线程绑定网络包处理器与公共查询桥（由 {@link VoxelCarveClient#init} 在客户端启动时调用一次）。
     */
    public static void init() {
        physicsDebris = ModList.get().isLoaded("physicsmod");
        SectionVoxelDamagePayload.setClientHandler(INSTANCE::receive);
        SectionVoxelOpsPayload.setClientHandler(INSTANCE::receiveOps);
        LevelVoxelDamageManager.setClientQueryBridge(INSTANCE);
    }

    /**
     * {@code O(1)} 判断指定方块所在 Section 或其直接相邻边界是否受到微体素损伤影响。
     * <p>
     * 供 {@link VoxelDamageBakedModel#getModelData} 做零分配快路径短路：未受影响 Section 直接透传原版模型。
     * <p>
     * <b>线程安全：</b>任意线程安全（含区块异步网格构建线程）。
     *
     * @param pos 目标方块世界坐标（不可为 {@code null}）
     * @return {@code true} 表示该 Section 内或其边界相邻格存在受损方块；否则返回 {@code false}
     */
    public boolean affectsSection(@NotNull BlockPos pos) {
        return !affectedSectionCounts.isEmpty() && affectedSectionCounts.containsKey(SectionPos.asLong(pos));
    }

    /**
     * 读取指定方块的客户端微体素损伤快照。
     * <p>
     * <b>线程安全：</b>任意线程安全。
     *
     * @param pos 目标方块世界坐标（不可为 {@code null}）
     * @return 不可变 {@link ClientBlockDamage} 快照；未受损返回 {@code null}
     */
    public @Nullable ClientBlockDamage get(@NotNull BlockPos pos) {
        ConcurrentHashMap<Integer, ClientBlockDamage> secMap = sections.get(SectionPos.asLong(pos));
        if (secMap == null) return null;
        return secMap.get(VoxelBitMath.sectionLocalIndex(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15));
    }

    /**
     * 读取指定方块的纯表面焦痕快照（任意线程安全）。
     */
    public @Nullable SurfaceScorch getSurfaceScorch(@NotNull BlockPos pos) {
        if (surfaceScorches.isEmpty()) return null;
        ConcurrentHashMap<Integer, SurfaceScorch> secMap = surfaceScorches.get(SectionPos.asLong(pos));
        if (secMap == null) return null;
        return secMap.get(VoxelBitMath.sectionLocalIndex(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15));
    }

    /**
     * 判断指定方块是否带有微体素空洞损伤或表面焦痕（用于切向羽化判定，任意线程安全）。
     */
    public boolean hasDamageOrSurfaceScorch(@NotNull BlockPos pos) {
        return get(pos) != null || getSurfaceScorch(pos) != null;
    }

    /**
     * O(1) 读取预计算的邻块暴露面位掩码（bit {@code dir.get3DDataValue()} 为 1 表示 {@code pos.relative(dir)} 存在微体素空洞）。
     *
     * @param pos 目标方块坐标
     * @return 6-bit 暴露面掩码；周围无受损邻块时返回 {@code 0}
     */
    public int getExposedNeighborFaceMask(@NotNull BlockPos pos) {
        if (exposedNeighborFaces.isEmpty()) return 0;
        Integer mask = exposedNeighborFaces.get(pos.asLong());
        return mask != null ? mask : 0;
    }

    /**
     * {@inheritDoc}
     * <p>
     * <b>线程安全：</b>任意线程安全。
     */
    @Override
    public boolean hasAnyDamage(@NotNull Level level) {
        return !affectedSectionCounts.isEmpty();
    }

    /**
     * {@inheritDoc}
     * <p>
     * <b>线程安全：</b>任意线程安全。
     */
    @Override
    public boolean hasDamage(@NotNull Level level, @NotNull BlockPos pos) {
        return get(pos) != null;
    }

    /**
     * {@inheritDoc}
     * <p>
     * <b>线程安全：</b>任意线程安全。
     */
    @Override
    public @Nullable long[] getHoleMask(@NotNull Level level, int bx, int by, int bz) {
        ConcurrentHashMap<Integer, ClientBlockDamage> secMap = sections.get(SectionPos.asLong(bx >> 4, by >> 4, bz >> 4));
        if (secMap == null) return null;
        ClientBlockDamage dmg = secMap.get(VoxelBitMath.sectionLocalIndex(bx & 15, by & 15, bz & 15));
        return dmg != null ? dmg.holes : null;
    }

    /**
     * {@inheritDoc}
     * <p>
     * <b>线程安全：</b>任意线程安全。
     */
    @Override
    public int getEffectiveHalfMask(@NotNull Level level, int bx, int by, int bz) {
        ConcurrentHashMap<Integer, ClientBlockDamage> secMap = sections.get(SectionPos.asLong(bx >> 4, by >> 4, bz >> 4));
        if (secMap == null) return VoxelHalfCollision.UNCHANGED;
        ClientBlockDamage dmg = secMap.get(VoxelBitMath.sectionLocalIndex(bx & 15, by & 15, bz & 15));
        return dmg != null ? dmg.effectiveHalfMask : VoxelHalfCollision.UNCHANGED;
    }

    /**
     * {@inheritDoc}
     * <p>
     * <b>线程安全：</b>任意线程安全（返回新构建的独立副本）。
     */
    @Override
    public @Nullable Int2IntOpenHashMap buildSectionCollisionHalfMasks(@NotNull SectionPos sectionPos) {
        if (VoxelDamageSettings.halfVoxelCollisionThreshold() <= 0f) return null;
        ConcurrentHashMap<Integer, ClientBlockDamage> secMap = sections.get(sectionPos.asLong());
        if (secMap == null || secMap.isEmpty()) return null;
        Int2IntOpenHashMap map = null;
        for (Map.Entry<Integer, ClientBlockDamage> entry : secMap.entrySet()) {
            int mask = entry.getValue().effectiveHalfMask;
            if (mask < 0) continue;
            if (map == null) map = new Int2IntOpenHashMap();
            map.put(entry.getKey().intValue(), mask);
        }
        return map;
    }

    /**
     * 处理服务端下发的 Section 位图快照包（用于区块首次加载与回退全量覆盖），
     * 更新客户端状态表、半格碰撞光照并在必要时标记 Section 待重烘焙。
     * <p>
     * <b>线程安全：</b>仅限客户端主线程调用。
     *
     * @param payload 解码后的位图快照载荷（不可为 {@code null}）
     */
    public void receive(@NotNull SectionVoxelDamagePayload payload) {
        Minecraft mc = Minecraft.getInstance();
        Level level = mc.level;
        if (level == null) return;

        SectionPos secPos = payload.sectionPos();
        long secLong = secPos.asLong();
        int baseX = secPos.minBlockX();
        int baseY = secPos.minBlockY();
        int baseZ = secPos.minBlockZ();
        BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
        float halfThreshold = VoxelDamageSettings.halfVoxelCollisionThreshold();

        for (SectionVoxelDamagePayload.BlockEntry entry : payload.entries()) {
            int localIdx = entry.localIndex() & 0xFFF;
            int lx = localIdx & 15;
            int ly = (localIdx >>> 4) & 15;
            int lz = (localIdx >>> 8) & 15;
            mutablePos.set(baseX + lx, baseY + ly, baseZ + lz);

            if (entry.trimmedMask().length == 0) {
                clearSurfaceScorch(secLong, localIdx, mutablePos);
                if (physicsDebris) DebrisHeat.rememberSurface(mutablePos);
                VoxelHeatOverlayRenderer.INSTANCE.removeBlock(mutablePos);
                VoxelDeferredHeatRenderer.INSTANCE.removeBlock(mutablePos);
                ConcurrentHashMap<Integer, ClientBlockDamage> secMap = sections.get(secLong);
                ClientBlockDamage removed = secMap != null ? secMap.remove(localIdx) : null;
                if (removed != null) {
                    adjustAffectedSections(mutablePos, -1);
                    if (secMap.isEmpty()) sections.remove(secLong, secMap);
                    markSectionDirtyForRebuild(secLong, mutablePos);
                    if (removed.effectiveHalfMask >= 0) {
                        level.getLightEngine().checkBlock(mutablePos.immutable());
                        LevelVoxelDamageManager.notifyClientCollisionChanged(level, secPos);
                    }
                }
            } else {
                long[] fullMask = VoxelBitMath.expandToFull(entry.trimmedMask());
                BlockState state = level.getBlockState(mutablePos);
                int effectiveHalf = !state.isAir()
                    ? VoxelHalfCollision.computeEffectiveHalfMask(VoxelSolidMaskCache.get(state), fullMask, halfThreshold)
                    : VoxelHalfCollision.UNCHANGED;
                ConcurrentHashMap<Integer, ClientBlockDamage> secMap =
                    sections.computeIfAbsent(secLong, k -> new ConcurrentHashMap<>());
                ClientBlockDamage newDamage = new ClientBlockDamage(
                    fullMask, versionCounter.getAndIncrement(), effectiveHalf, entry.scorchLevel()
                );
                ClientBlockDamage old = secMap.put(localIdx, newDamage);
                if (old == null) {
                    adjustAffectedSections(mutablePos, +1);
                }
                markSectionDirtyForRebuild(secLong, mutablePos);
                int oldHalf = old != null ? old.effectiveHalfMask : VoxelHalfCollision.UNCHANGED;
                if (oldHalf != effectiveHalf) {
                    level.getLightEngine().checkBlock(mutablePos.immutable());
                    LevelVoxelDamageManager.notifyClientCollisionChanged(level, secPos);
                }
            }
        }
    }

    /**
     * 处理服务端下发的确定性雕刻/恢复原语包：在本地重放球形/圆台雕刻、6-邻域悬空剪枝与向心恢复，
     * 同时按距离与预算节流生成方块碎屑粒子、本地破坏音效与红热余温叠画贴片。
     * <p>
     * <b>线程安全：</b>仅限客户端主线程调用。
     *
     * @param payload 解码后的原语同步载荷（不可为 {@code null}）
     */
    public void receiveOps(@NotNull SectionVoxelOpsPayload payload) {
        Minecraft mc = Minecraft.getInstance();
        Level level = mc.level;
        if (level == null) return;

        SectionPos secPos = payload.sectionPos();
        VoxelSpaceRegistry.ResolvedSpace resolvedSpace =
            VoxelSpaceRegistry.resolveChunkWithProvider(level, secPos.x(), secPos.z());
        VoxelSpaceProvider spaceProvider = resolvedSpace != null ? resolvedSpace.provider() : null;
        VoxelSpaceProvider.ChunkTransform spaceTransform = resolvedSpace != null ? resolvedSpace.transform() : null;
        Object spaceKey = spaceTransform != null ? VoxelSpaceRegistry.getSpaceKeySafe(spaceTransform) : null;
        boolean canEmitHeat = (spaceTransform == null) || (spaceKey != null);
        VoxelSpaceProvider heatProvider = spaceKey != null ? spaceProvider : null;
        VoxelSpaceProvider.ChunkTransform heatTransform = spaceKey != null ? spaceTransform : null;
        long secLong = secPos.asLong();
        int baseX = secPos.minBlockX();
        int baseY = secPos.minBlockY();
        int baseZ = secPos.minBlockZ();
        BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
        float halfThreshold = VoxelDamageSettings.halfVoxelCollisionThreshold();

        for (SectionVoxelOpsPayload.Op op : payload.ops()) {
            if (op instanceof SectionVoxelOpsPayload.Op.ClearBlocks cb) {
                boolean anyCollisionChanged = false;
                for (short rawIdx : cb.localIndices()) {
                    int localIdx = rawIdx & 0xFFF;
                    mutablePos.set(
                        baseX + (localIdx & 15),
                        baseY + ((localIdx >>> 4) & 15),
                        baseZ + ((localIdx >>> 8) & 15)
                    );
                    var removed = clearLocal(level, secLong, localIdx, mutablePos);
                    if (physicsDebris) PhysicsDebris.clear(mutablePos, removed == null ? null : removed.holes,
                            (rawIdx & SectionVoxelOpsPayload.COLLAPSE) != 0);
                    anyCollisionChanged |= removed != null && removed.effectiveHalfMask >= 0;
                }
                if (anyCollisionChanged) {
                    LevelVoxelDamageManager.notifyClientCollisionChanged(level, secPos);
                }
            } else if (op instanceof SectionVoxelOpsPayload.Op.SurfaceMark sm) {
                Vec3 origin = new Vec3(sm.originX(), sm.originY(), sm.originZ());
                int baseScorch = VoxelCarveProfile.unpackScorchLevel(sm.styleByte());
                float heat = VoxelCarveProfile.unpackHeat(sm.styleByte());
                float baseTau = VoxelDamageSettings.heatCoolingTimeConstantSeconds();
                int n = Math.min(sm.localIndices().length, sm.faceMasks().length);
                float featureRadius = 1.4f;
                float radialExtent = 1.4f;
                if (canEmitHeat && heat > 0.03f && baseTau > 0.001f && n > 0) {
                    double maxD2 = 0.0;
                    for (int i = 0; i < n; i++) {
                        int idx = sm.localIndices()[i] & 0xFFF;
                        double cx = baseX + (idx & 15) + 0.5 - origin.x;
                        double cy = baseY + ((idx >>> 4) & 15) + 0.5 - origin.y;
                        double cz = baseZ + ((idx >>> 8) & 15) + 0.5 - origin.z;
                        double d2 = cx * cx + cy * cy + cz * cz;
                        if (d2 > maxD2) maxD2 = d2;
                    }
                    if (maxD2 > 0.0) {
                        double maxDist = Math.sqrt(maxD2);
                        featureRadius = (float) Math.max(0.8, Math.min(6.0, maxDist));
                        radialExtent = (float) Math.max(0.8, Math.min(31.5, maxDist));
                    }
                }
                float scaleFactor = VoxelCarveMath.scaleThermalFactor(featureRadius);
                for (int i = 0; i < n; i++) {
                    int localIdx = sm.localIndices()[i] & 0xFFF;
                    int faceMask = sm.faceMasks()[i] & 0x3F;
                    if (faceMask == 0) continue;
                    int bx = baseX + (localIdx & 15);
                    int by = baseY + ((localIdx >>> 4) & 15);
                    int bz = baseZ + ((localIdx >>> 8) & 15);
                    mutablePos.set(bx, by, bz);
                    BlockState state = level.getBlockState(mutablePos);
                    if (state.isAir() || LevelVoxelDamageManager.isColdSurfaceBlock(state)) continue;
                    VoxelSolidMaskCache.Entry solidEntry = VoxelSolidMaskCache.get(state);
                    if (solidEntry.solidCount <= 0) continue;

                    if (baseScorch > 0) {
                        int blockScorch = VoxelCarveMath.radialScorchLevel(origin, mutablePos, baseScorch);
                        if (blockScorch > 0) {
                            applyClientSurfaceScorch(secLong, localIdx, mutablePos, faceMask, blockScorch, state);
                        }
                    }
                    if (canEmitHeat && heat > 0.03f && baseTau > 0.001f) {
                        float blockTau = baseTau * VoxelCarveMath.materialThermalFactor(state) * scaleFactor;
                        if (VoxelDeferredHeatRenderer.INSTANCE.isEnabled()) {
                            VoxelDeferredHeatRenderer.INSTANCE.addSurfaceHeat(
                                bx, by, bz, faceMask, origin, heat, blockTau, radialExtent,
                                heatProvider, spaceKey, heatTransform
                            );
                        } else {
                            ClientBlockDamage selfDmg = get(mutablePos);
                            float[] quadData = VoxelDamageMeshBuilder.extractSurfaceMarkHeatQuads(
                                solidEntry.mask, selfDmg != null ? selfDmg.holes : null, faceMask, bx, by, bz, origin, heat, blockTau
                            );
                            if (quadData.length >= VoxelHeatOverlayRenderer.FLOATS_PER_QUAD) {
                                VoxelHeatOverlayRenderer.INSTANCE.addSurfacePatch(
                                    bx, by, bz, faceMask, quadData, heat,
                                    heatProvider, spaceKey, heatTransform
                                );
                            }
                        }
                    }
                }
            } else if (op instanceof SectionVoxelOpsPayload.Op.Carve s) {
                VoxelCarveReplay replay = new VoxelCarveReplay(s);
                boolean anyCollisionChanged = false;
                float heat = replay.heat();
                float baseTau = VoxelDamageSettings.heatCoolingTimeConstantSeconds();
                boolean emitHeat = canEmitHeat && heat > 0.03f && baseTau > 0.001f;
                int n = s.localIndices().length;
                int[] heatLocalIndices = emitHeat ? new int[n] : null;
                long[][] heatDeltas = emitHeat ? new long[n][] : null;
                float[] heatRadii = emitHeat ? new float[n] : null;
                float[] heatRadialExtents = emitHeat ? new float[n] : null;
                int heatCount = 0;
                boolean impact = s.impactEffects() == VoxelCarveProfile.ImpactEffects.DEFAULT;
                int batchCarved = 0, bestCarved = 0;
                BlockState bestState = null;
                double bestX = 0, bestY = 0, bestZ = 0;

                for (int i = 0; i < n; i++) {
                    int localIdx = s.localIndices()[i] & 0xFFF;
                    mutablePos.set(
                        baseX + (localIdx & 15),
                        baseY + ((localIdx >>> 4) & 15),
                        baseZ + ((localIdx >>> 8) & 15)
                    );
                    BlockState state = level.getBlockState(mutablePos);
                    boolean collapse = (s.localIndices()[i] & SectionVoxelOpsPayload.COLLAPSE) != 0;
                    if (collapse || state.isAir() || state.is(Blocks.WATER)) {
                        if (physicsDebris) {
                            var previous = get(mutablePos);
                            PhysicsDebris.capture(mutablePos, previous == null ? null : previous.holes, replay, i, collapse);
                        }
                        if (collapse) {
                            var removed = clearLocal(level, secLong, localIdx, mutablePos);
                            anyCollisionChanged |= removed != null && removed.effectiveHalfMask >= 0;
                        }
                        continue;
                    }
                    VoxelSolidMaskCache.Entry solidEntry = VoxelSolidMaskCache.get(state);
                    if (solidEntry.solidCount <= 0) continue;
                    ConcurrentHashMap<Integer, ClientBlockDamage> curSec = sections.get(secLong);
                    ClientBlockDamage existing = curSec != null ? curSec.get(localIdx) : null;
                    long[] delta = replay.delta(i, mutablePos, solidEntry.mask, existing != null ? existing.holes : null);
                    if (delta == null) continue;
                    int newlyCarved = impact ? VoxelBitMath.countBits(delta) : 0;
                    int blockScorch = replay.scorchLevelFor(mutablePos);
                    long[] holes = applyClientDelta(secLong, localIdx, mutablePos, solidEntry, existing, delta, halfThreshold, blockScorch);
                    if (heatLocalIndices != null) {
                        heatLocalIndices[heatCount] = localIdx;
                        heatDeltas[heatCount] = delta;
                        heatRadii[heatCount] = replay.featureRadius(i);
                        heatRadialExtents[heatCount] = replay.heatRadialExtent(i);
                        heatCount++;
                    }

                    if (newlyCarved > 0) {
                        batchCarved += newlyCarved;
                        Vec3 origin = replay.effectCenter(mutablePos);
                        Vec3 worldFx = new Vec3(
                                clamp(origin.x, mutablePos.getX(), mutablePos.getX() + 1.0),
                                clamp(origin.y, mutablePos.getY(), mutablePos.getY() + 1.0),
                                clamp(origin.z, mutablePos.getZ(), mutablePos.getZ() + 1.0));
                        if (spaceTransform != null) worldFx = VoxelSpaceRegistry.toWorldSafe(spaceTransform, worldFx);
                        if (debrisParticlesThisTick < MAX_DEBRIS_PARTICLES_PER_TICK
                                && mc.gameRenderer.getMainCamera().getPosition().distanceToSqr(worldFx) <= FX_MAX_DIST_SQR) {
                            var spray = new DebrisSpray(mutablePos.immutable(), solidEntry.mask, delta, holes,
                                    box -> !level.getBlockCollisions(null, box).iterator().hasNext());
                            spawnDebrisParticles(level, state, spray, s, origin, newlyCarved, spaceTransform, worldFx);
                        }
                        if (newlyCarved > bestCarved) {
                            bestCarved = newlyCarved;
                            bestState = state;
                            bestX = worldFx.x; bestY = worldFx.y; bestZ = worldFx.z;
                        }
                    }
                }
                if (anyCollisionChanged) LevelVoxelDamageManager.notifyClientCollisionChanged(level, secPos);
                if (heatCount > 0) {
                    emitHeatPatches(
                        level, secLong, baseX, baseY, baseZ,
                        heatLocalIndices, heatDeltas, heatRadii, heatRadialExtents, heatCount, heat, baseTau, replay.origin(),
                        heatProvider, spaceKey, heatTransform, mutablePos
                    );
                }
                if (bestState != null && batchCarved > 0) {
                    playCarveSound(mc, level, bestState, bestX, bestY, bestZ, batchCarved);
                }
            } else if (op instanceof SectionVoxelOpsPayload.Op.RecoverGrow rg) {
                ConcurrentHashMap<Integer, ClientBlockDamage> secMap = sections.get(secLong);
                if (secMap == null) continue;
                int steps = Math.max(1, rg.steps() & 0xFF);
                BlockPos.MutableBlockPos neighborCursor = new BlockPos.MutableBlockPos();
                boolean anyCollisionChanged = false;

                for (short rawIdx : rg.localIndices()) {
                    int localIdx = rawIdx & 0xFFF;
                    ClientBlockDamage existing = secMap.get(localIdx);
                    if (existing == null) continue;
                    int bx = baseX + (localIdx & 15);
                    int by = baseY + ((localIdx >>> 4) & 15);
                    int bz = baseZ + ((localIdx >>> 8) & 15);
                    mutablePos.set(bx, by, bz);
                    BlockState state = level.getBlockState(mutablePos);
                    if (state.isAir()) {
                        secMap.remove(localIdx);
                        adjustAffectedSections(mutablePos, -1);
                        VoxelHeatOverlayRenderer.INSTANCE.removeBlock(mutablePos);
                        VoxelDeferredHeatRenderer.INSTANCE.removeBlock(mutablePos);
                        markSectionDirtyForRebuild(secLong, mutablePos);
                        if (existing.effectiveHalfMask >= 0) {
                            level.getLightEngine().checkBlock(mutablePos.immutable());
                            anyCollisionChanged = true;
                        }
                        continue;
                    }
                    VoxelSolidMaskCache.Entry solidEntry = VoxelSolidMaskCache.get(state);
                    VoxelRecoveryGrower.GrowResult res = VoxelRecoveryGrower.computeGrow(
                        solidEntry.mask,
                        existing.holes,
                        dirIdx -> getClientNeighborRemainingSolid(
                            level, bx + PRUNE_DX[dirIdx], by + PRUNE_DY[dirIdx], bz + PRUNE_DZ[dirIdx], neighborCursor
                        ),
                        steps
                    );
                    if (res.fullyHealed()) {
                        secMap.remove(localIdx);
                        adjustAffectedSections(mutablePos, -1);
                        VoxelHeatOverlayRenderer.INSTANCE.removeBlock(mutablePos);
                        VoxelDeferredHeatRenderer.INSTANCE.removeBlock(mutablePos);
                        markSectionDirtyForRebuild(secLong, mutablePos);
                        if (existing.effectiveHalfMask >= 0) {
                            level.getLightEngine().checkBlock(mutablePos.immutable());
                            anyCollisionChanged = true;
                        }
                    } else {
                        int nextHalf = VoxelHalfCollision.computeEffectiveHalfMask(solidEntry, res.nextHoles(), halfThreshold);
                        int nextScorch = VoxelRecoveryGrower.decayScorchLevel(existing.scorchLevel, steps);
                        ClientBlockDamage updated = new ClientBlockDamage(
                            res.nextHoles(), versionCounter.getAndIncrement(), nextHalf, nextScorch
                        );
                        secMap.put(localIdx, updated);
                        markSectionDirtyForRebuild(secLong, mutablePos);
                        if (nextHalf != existing.effectiveHalfMask) {
                            level.getLightEngine().checkBlock(mutablePos.immutable());
                            anyCollisionChanged = true;
                        }
                    }
                }
                if (secMap.isEmpty()) sections.remove(secLong, secMap);
                if (anyCollisionChanged) {
                    LevelVoxelDamageManager.notifyClientCollisionChanged(level, secPos);
                }
            }
        }
    }

    /**
     * 客户端主线程清除单格的战损和表面效果，调用方按区段合并碰撞刷新。
     * @param level 客户端世界
     * @param secLong 所在区段的打包坐标
     * @param localIdx 区段内的方块索引，范围 0 至 4095
     * @param pos 方块世界坐标
     * @return 清除前的战损，无记录时为空
     */
    private @Nullable ClientBlockDamage clearLocal(Level level, long secLong, int localIdx, BlockPos pos) {
        clearSurfaceScorch(secLong, localIdx, pos);
        if (physicsDebris) DebrisHeat.rememberSurface(pos);
        VoxelHeatOverlayRenderer.INSTANCE.removeBlock(pos);
        VoxelDeferredHeatRenderer.INSTANCE.removeBlock(pos);
        var secMap = sections.get(secLong);
        if (secMap == null) return null;
        var removed = secMap.remove(localIdx);
        if (removed != null) {
            adjustAffectedSections(pos, -1);
            markSectionDirtyForRebuild(secLong, pos);
            if (removed.effectiveHalfMask >= 0) level.getLightEngine().checkBlock(pos.immutable());
            if (secMap.isEmpty()) sections.remove(secLong, secMap);
        }
        return removed;
    }

    /**
     * 客户端主线程从真实孔口发射通道碎屑，从爆坑自由表面发射径向碎屑。
     * @param level 客户端世界
     * @param state 粒子使用的方块材质
     * @param spray 本格孔口探测与发射环境
     * @param op 本次雕刻原语
     * @param origin 存储空间中的爆心或参考点
     * @param newlyCarved 本格削除体素数，范围 1 至 4096
     * @param transform 存储空间到世界空间的变换，普通地形为空
     * @param worldFx 无方向反馈使用的世界坐标
     */
    private void spawnDebrisParticles(
            Level level, BlockState state, DebrisSpray spray, SectionVoxelOpsPayload.Op.Carve op,
            Vec3 origin, int newlyCarved,
            @Nullable VoxelSpaceProvider.ChunkTransform transform, Vec3 worldFx
    ) {
        int desired = newlyCarved >= 600 ? 4 : (newlyCarved >= 200 ? 3 : (newlyCarved >= 40 ? 2 : 1));
        int budget = MAX_DEBRIS_PARTICLES_PER_TICK - debrisParticlesThisTick;
        int count = Math.min(desired, budget);
        BlockParticleOption particleData = new BlockParticleOption(ParticleTypes.BLOCK, state);
        RandomSource rand = level.getRandom();
        float heat = physicsDebris ? Math.max(DebrisHeat.surface(spray.pos()), VoxelCarveProfile.unpackHeat(op.styleByte())
                * VoxelCarveMath.radialHeatFactor(origin, spray.pos().getX() + 0.5, spray.pos().getY() + 0.5, spray.pos().getZ() + 0.5)) : 0;
        if (op instanceof SectionVoxelOpsPayload.Op.ConeCarve
                || op instanceof SectionVoxelOpsPayload.Op.PerBlockSphere
                || op instanceof SectionVoxelOpsPayload.Op.FieldCarve field && field.field().origin() != null) {
            BiConsumer<Vec3, Vec3> emit = (point, velocity) -> {
                if (transform != null) {
                    Vec3 end = VoxelSpaceRegistry.toWorldSafe(transform, point.add(velocity));
                    point = VoxelSpaceRegistry.toWorldSafe(transform, point);
                    velocity = end.subtract(point);
                }
                // Physics Mod 将方块粒子的输入速度乘以 2，原版粒子构造器会归一化输入方向。
                spawnDust(level, particleData, point, velocity.scale(0.5), heat);
            };
            if (op instanceof SectionVoxelOpsPayload.Op.ConeCarve cone) {
                debrisParticlesThisTick += spray.projectile(cone, desired, budget, rand, emit);
            } else {
                blastParticles.add(rand, share -> spray.blast(origin, Math.min(count, share), rand, emit));
            }
            return;
        }
        for (int i = 0; i < count; i++) {
            double ox = (rand.nextDouble() - 0.5) * 0.35;
            double oy = (rand.nextDouble() - 0.5) * 0.35;
            double oz = (rand.nextDouble() - 0.5) * 0.35;
            double vx = (rand.nextDouble() - 0.5) * 0.28;
            double vy = 0.06 + rand.nextDouble() * 0.18;
            double vz = (rand.nextDouble() - 0.5) * 0.28;
            spawnDust(level, particleData, worldFx.add(ox, oy, oz), new Vec3(vx, vy, vz), heat);
        }
        debrisParticlesThisTick += count;
    }

    /**
     * 客户端主线程为一次粒子提交绑定热量，物理模组同步转换时读取。
     * @param level 客户端世界
     * @param data 来源材质
     * @param p 世界坐标，单位为格
     * @param v 输入速度，物理模组以两倍数值作为格每秒
     * @param heat 归一化温度，零表示无红热
     */
    private static void spawnDust(Level level, BlockParticleOption data, Vec3 p, Vec3 v, float heat) {
        if (heat > VoxelCarveMath.VISIBLE_TEMP_CUTOFF) {
            DebrisHeat.withDust(data.getState(), heat, () -> level.addParticle(data, p.x, p.y, p.z, v.x, v.y, v.z));
        } else {
            level.addParticle(data, p.x, p.y, p.z, v.x, v.y, v.z);
        }
    }

    @SuppressWarnings("deprecation")
    private void playCarveSound(
        Minecraft mc, Level level, BlockState state, double x, double y, double z, int totalCarved
    ) {
        Vec3 cam = mc.gameRenderer.getMainCamera().getPosition();
        double dx = x - cam.x, dy = y - cam.y, dz = z - cam.z;
        if (dx * dx + dy * dy + dz * dz > FX_MAX_DIST_SQR) return;

        if (tickCounter - soundWindowTick >= SOUND_WINDOW_TICKS) {
            soundWindowTick = tickCounter;
            soundsInWindow = 0;
        }
        if (soundsInWindow >= MAX_SOUNDS_PER_WINDOW) return;
        soundsInWindow++;

        SoundType soundType = state.getSoundType();
        RandomSource rand = level.getRandom();
        if (totalCarved < 200) {
            float volume = Math.min(0.75f, 0.35f + totalCarved / 600f);
            float pitch = 1.15f + rand.nextFloat() * 0.30f;
            level.playLocalSound(x, y, z, soundType.getHitSound(), SoundSource.BLOCKS, volume, pitch, false);
        } else {
            float volume = Math.min(1.0f, 0.55f + totalCarved / 2400f);
            float pitch = 0.78f + rand.nextFloat() * 0.22f;
            level.playLocalSound(x, y, z, soundType.getBreakSound(), SoundSource.BLOCKS, volume, pitch, false);
        }
    }

    private void emitHeatPatches(
        Level level, long secLong, int baseX, int baseY, int baseZ,
        int[] localIndices, long[][] deltas, float[] featureRadii, float[] radialExtents, int count, float heat, float baseTau,
        @Nullable Vec3 origin,
        @Nullable VoxelSpaceProvider spaceProvider,
        @Nullable Object spaceKey,
        @Nullable VoxelSpaceProvider.ChunkTransform spaceTransform,
        BlockPos.MutableBlockPos mutablePos
    ) {
        ConcurrentHashMap<Integer, ClientBlockDamage> secMap = sections.get(secLong);
        if (secMap == null) return;
        boolean useDeferred = VoxelDeferredHeatRenderer.INSTANCE.isEnabled();
        BlockPos.MutableBlockPos neighborCursor = new BlockPos.MutableBlockPos();
        for (int i = 0; i < count; i++) {
            int localIdx = localIndices[i];
            ClientBlockDamage dmg = secMap.get(localIdx);
            if (dmg == null) continue;
            int bx = baseX + (localIdx & 15);
            int by = baseY + ((localIdx >>> 4) & 15);
            int bz = baseZ + ((localIdx >>> 8) & 15);
            mutablePos.set(bx, by, bz);
            BlockState state = level.getBlockState(mutablePos);
            if (state.isAir()) continue;
            VoxelSolidMaskCache.Entry solidEntry = VoxelSolidMaskCache.get(state);
            if (solidEntry.solidCount <= 0) continue;

            float scaleFactor = VoxelCarveMath.scaleThermalFactor(featureRadii[i]);
            float blockTau = baseTau * VoxelCarveMath.materialThermalFactor(state) * scaleFactor;
            int exposedMask = 0;
            for (Direction dir : DIRECTIONS) {
                int nx = bx + dir.getStepX();
                int ny = by + dir.getStepY();
                int nz = bz + dir.getStepZ();
                neighborCursor.set(nx, ny, nz);
                BlockState nState = level.getBlockState(neighborCursor);
                ClientBlockDamage nDmg = get(neighborCursor);
                if (!useDeferred && (!nState.isSolidRender(level, neighborCursor) || nDmg != null)) {
                    exposedMask |= (1 << dir.get3DDataValue());
                }
                // 穿孔投影红热：当前块 delta 触及紧贴邻块边界时，将洞口直接投影到邻块实心朝向面
                if (!nState.isAir() && !LevelVoxelDamageManager.isColdSurfaceBlock(nState)) {
                    VoxelSolidMaskCache.Entry nSolid = VoxelSolidMaskCache.get(nState);
                    if (nSolid.solidCount > 0) {
                        float nbTau = baseTau * VoxelCarveMath.materialThermalFactor(nState) * scaleFactor;
                        if (useDeferred) {
                            VoxelDeferredHeatRenderer.INSTANCE.addProjectedHeat(
                                nx, ny, nz, nSolid.mask, nDmg != null ? nDmg.holes : null,
                                deltas[i], dir, origin, heat, nbTau, radialExtents[i],
                                spaceProvider, spaceKey, spaceTransform
                            );
                        } else {
                            float[] projQuads = VoxelDamageMeshBuilder.extractProjectedFaceHeatQuads(
                                nSolid.mask, nDmg != null ? nDmg.holes : null, deltas[i], dir, nx, ny, nz, origin, heat, nbTau
                            );
                            if (projQuads.length >= VoxelHeatOverlayRenderer.FLOATS_PER_QUAD) {
                                VoxelHeatOverlayRenderer.INSTANCE.addProjectedPatch(
                                    nx, ny, nz, 1 << dir.getOpposite().get3DDataValue(), projQuads, heat,
                                    spaceProvider, spaceKey, spaceTransform
                                );
                            }
                        }
                    }
                }
            }
            if (useDeferred) {
                VoxelDeferredHeatRenderer.INSTANCE.addCarveHeat(
                    bx, by, bz, solidEntry.mask, dmg.holes, deltas[i], origin, heat, blockTau, radialExtents[i],
                    spaceProvider, spaceKey, spaceTransform
                );
            } else {
                float[] quadData = VoxelDamageMeshBuilder.extractHeatQuads(
                    solidEntry.mask, dmg.holes, deltas[i], exposedMask, bx, by, bz, origin, heat, blockTau
                );
                if (quadData.length >= VoxelHeatOverlayRenderer.FLOATS_PER_QUAD) {
                    VoxelHeatOverlayRenderer.INSTANCE.addPatch(
                        bx, by, bz, quadData, heat, spaceProvider, spaceKey, spaceTransform
                    );
                }
            }
        }
    }

    void applyClientSurfaceScorch(
        long secLong, int localIdx, BlockPos pos, int faceMask, int scorchLevel, BlockState state
    ) {
        int delay = VoxelDamageSettings.recoveryDelayTicks();
        int nextFade = delay > 0 ? tickCounter + delay : Integer.MAX_VALUE;
        ConcurrentHashMap<Integer, SurfaceScorch> secMap =
            surfaceScorches.computeIfAbsent(secLong, k -> new ConcurrentHashMap<>());
        SurfaceScorch old = secMap.get(localIdx);
        int mergedMask = (old != null && old.expectedState == state ? old.faceMask : 0) | faceMask;
        int mergedLevel = Math.max(old != null && old.expectedState == state ? old.scorchLevel : 0, Math.min(15, scorchLevel));
        secMap.put(localIdx, new SurfaceScorch(mergedMask, mergedLevel, state, nextFade));
        if (old == null) {
            addSectionCount(secLong, +1);
        }
        markSectionDirtyForRebuild(secLong, pos);
    }

    private void clearSurfaceScorch(long secLong, int localIdx, BlockPos pos) {
        ConcurrentHashMap<Integer, SurfaceScorch> secMap = surfaceScorches.get(secLong);
        if (secMap == null) return;
        SurfaceScorch removed = secMap.remove(localIdx);
        if (removed != null) {
            addSectionCount(secLong, -1);
            if (secMap.isEmpty()) surfaceScorches.remove(secLong, secMap);
            markSectionDirtyForRebuild(secLong, pos);
        }
    }

    private void tickSurfaceScorchFade() {
        if (surfaceScorches.isEmpty() || (tickCounter % 10) != 0) return;
        Level level = Minecraft.getInstance().level;
        if (level == null) return;
        int delay = VoxelDamageSettings.recoveryDelayTicks();
        int stepTicks = VoxelDamageSettings.recoveryStepTicks();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (Map.Entry<Long, ConcurrentHashMap<Integer, SurfaceScorch>> secEntry : surfaceScorches.entrySet()) {
            long secLong = secEntry.getKey();
            ConcurrentHashMap<Integer, SurfaceScorch> secMap = secEntry.getValue();
            SectionPos secPos = SectionPos.of(secLong);
            int baseX = secPos.minBlockX(), baseY = secPos.minBlockY(), baseZ = secPos.minBlockZ();
            for (Map.Entry<Integer, SurfaceScorch> entry : secMap.entrySet()) {
                SurfaceScorch ss = entry.getValue();
                int localIdx = entry.getKey();
                cursor.set(baseX + (localIdx & 15), baseY + ((localIdx >>> 4) & 15), baseZ + ((localIdx >>> 8) & 15));
                if (level.getBlockState(cursor) != ss.expectedState) {
                    if (secMap.remove(localIdx, ss)) {
                        addSectionCount(secLong, -1);
                        markSectionDirtyForRebuild(secLong, cursor);
                    }
                    continue;
                }
                if (delay <= 0 || ss.nextFadeTick == Integer.MAX_VALUE || tickCounter < ss.nextFadeTick) continue;
                if (stepTicks <= 0 || ss.scorchLevel <= 1) {
                    if (secMap.remove(localIdx, ss)) {
                        addSectionCount(secLong, -1);
                        markSectionDirtyForRebuild(secLong, cursor);
                    }
                } else {
                    secMap.put(localIdx, new SurfaceScorch(ss.faceMask, ss.scorchLevel - 1, ss.expectedState, tickCounter + stepTicks));
                    markSectionDirtyForRebuild(secLong, cursor);
                }
            }
            if (secMap.isEmpty()) {
                surfaceScorches.remove(secLong, secMap);
            }
        }
    }

    private @Nullable long[] getClientNeighborRemainingSolid(
        Level level, int nx, int ny, int nz, BlockPos.MutableBlockPos cursor
    ) {
        cursor.set(nx, ny, nz);
        BlockState state = level.getBlockState(cursor);
        if (state.isAir()) return null;
        VoxelSolidMaskCache.Entry solidEntry = VoxelSolidMaskCache.get(state);
        if (solidEntry.solidCount <= 0) return null;
        long[] holes = getHoleMask(level, nx, ny, nz);
        if (holes == null) {
            return solidEntry.isFullCube ? VoxelBitMath.FULL_BLOCK_MASK : solidEntry.mask;
        }
        long[] orig = solidEntry.mask;
        long[] rem = new long[VoxelBitMath.WORD_COUNT];
        boolean any = false;
        for (int w = 0; w < VoxelBitMath.WORD_COUNT; w++) {
            long v = orig[w] & ~holes[w];
            rem[w] = v;
            if (v != 0L) any = true;
        }
        return any ? rem : null;
    }

    /**
     * 客户端主线程提交单格战损，同步更新碰撞、光照与表面缓存。
     * @param secLong 区段的打包坐标
     * @param localIdx 区段内目标索引，范围 0 至 4095
     * @param pos 所在格的世界坐标
     * @param solidEntry 完整材料
     * @param existing 提交前的战损，首次命中为空
     * @param delta 本次削除的体素
     * @param halfThreshold 半格碰撞阈值
     * @param scorchLevel 焦黑等级，范围 0 至 15
     * @return 当前空洞的只读快照
     */
    private long[] applyClientDelta(
        long secLong, int localIdx, BlockPos pos, VoxelSolidMaskCache.Entry solidEntry,
        @Nullable ClientBlockDamage existing, long[] delta, float halfThreshold, int scorchLevel
    ) {
        long[] merged = existing != null ? existing.holes.clone() : new long[VoxelBitMath.WORD_COUNT];
        for (int w = 0; w < VoxelBitMath.WORD_COUNT; w++) {
            merged[w] |= delta[w];
        }
        VoxelHeatOverlayRenderer.INSTANCE.pruneBlockQuads(pos.getX(), pos.getY(), pos.getZ(), merged);
        VoxelDeferredHeatRenderer.INSTANCE.pruneBlock(pos.getX(), pos.getY(), pos.getZ(), merged);
        int mergedScorch = Math.max(existing != null ? existing.scorchLevel : 0, Math.max(0, Math.min(15, scorchLevel)));
        int effectiveHalf = VoxelHalfCollision.computeEffectiveHalfMask(solidEntry, merged, halfThreshold);
        ClientBlockDamage newDamage = new ClientBlockDamage(
            merged, versionCounter.getAndIncrement(), effectiveHalf, mergedScorch
        );
        ClientBlockDamage prev = storeBlockDamage(secLong, localIdx, pos, newDamage);
        int prevHalf = prev != null ? prev.effectiveHalfMask : VoxelHalfCollision.UNCHANGED;
        if (prevHalf != effectiveHalf) {
            Level lvl = Minecraft.getInstance().level;
            if (lvl != null) {
                lvl.getLightEngine().checkBlock(pos.immutable());
                LevelVoxelDamageManager.notifyClientCollisionChanged(lvl, SectionPos.of(secLong));
            }
        }
        return merged;
    }

    @Nullable ClientBlockDamage storeBlockDamage(
        long secLong, int localIdx, BlockPos pos, ClientBlockDamage newDamage
    ) {
        ConcurrentHashMap<Integer, ClientBlockDamage> secMap =
            sections.computeIfAbsent(secLong, k -> new ConcurrentHashMap<>());
        ClientBlockDamage prev = secMap.put(localIdx, newDamage);
        if (prev == null) {
            adjustAffectedSections(pos, +1);
        }
        markSectionDirtyForRebuild(secLong, pos);
        return prev;
    }

    boolean hasPendingDirtySection(long secLong) {
        return pendingDirtySections.contains(secLong);
    }

    /**
     * 客户端主线程在每刻末尾发射爆坑粒子并重置预算，驱动余温烟雾衰减并按配置间隔刷新区段。
     * <p>
     * <b>调用线程：</b>客户端主线程（Forge 事件总线）。
     *
     * @param event 客户端 tick 结束事件
     */
    @SubscribeEvent
    public void onClientTickEnd(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        tickCounter++;
        if (physicsDebris) PhysicsDebris.nextTick();
        blastParticles.flush(MAX_DEBRIS_PARTICLES_PER_TICK - debrisParticlesThisTick);
        debrisParticlesThisTick = 0;
        VoxelHeatOverlayRenderer.INSTANCE.tickCoolingSmoke();
        VoxelDeferredHeatRenderer.INSTANCE.tickCoolingSmoke();
        tickSurfaceScorchFade();
        if (pendingDirtySections.isEmpty()) return;
        int interval = Math.max(1, VoxelDamageSettings.clientRebuildIntervalTicks());
        if (tickCounter % interval != 0) return;

        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            pendingDirtySections.clear();
            return;
        }
        LongIterator it = pendingDirtySections.iterator();
        while (it.hasNext()) {
            long secLong = it.nextLong();
            mc.levelRenderer.setSectionDirty(
                SectionPos.x(secLong),
                SectionPos.y(secLong),
                SectionPos.z(secLong)
            );
        }
        pendingDirtySections.clear();
    }

    /**
     * 清理指定区块在客户端缓存中的全部 Section 损伤快照、表面焦痕、红热条目与受影响计数，
     * 并在清理包含半格碰撞缩减的方块时通知客户端碰撞监听器（仅限活跃客户端世界的主线程调用）。
     *
     * @param level    客户端世界实例
     * @param chunkPos 待清理的区块坐标
     */
    @Override
    public void clearChunk(@NotNull Level level, @NotNull ChunkPos chunkPos) {
        if (!level.isClientSide()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level != level) return;
        if (!mc.isSameThread()) {
            throw new IllegalStateException("clearClientChunk must be called on the client main thread");
        }
        if (physicsDebris) PhysicsDebris.unload(chunkPos);
        clearChunkInternal(
            chunkPos,
            level.getMinSection(),
            level.getMaxSection(),
            secPos -> LevelVoxelDamageManager.notifyClientCollisionChanged(level, secPos)
        );
    }

    void clearChunkInternal(
        @NotNull ChunkPos chunkPos,
        int minSec,
        int maxSec,
        @Nullable Consumer<SectionPos> onCollisionChanged
    ) {
        if (VoxelDeferredHeatRenderer.INSTANCE.activeBlockCount() > 0) {
            VoxelDeferredHeatRenderer.INSTANCE.removeChunk(chunkPos.x, chunkPos.z);
        }
        if (VoxelHeatOverlayRenderer.INSTANCE.activePatchCount() > 0) {
            VoxelHeatOverlayRenderer.INSTANCE.removeChunk(chunkPos.x, chunkPos.z);
        }
        BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
        int baseX = chunkPos.getMinBlockX();
        int baseZ = chunkPos.getMinBlockZ();
        for (int sy = minSec; sy < maxSec; sy++) {
            long secLong = SectionPos.asLong(chunkPos.x, sy, chunkPos.z);
            int baseY = sy << 4;
            ConcurrentHashMap<Integer, SurfaceScorch> removedSurf = surfaceScorches.remove(secLong);
            if (removedSurf != null && !removedSurf.isEmpty()) {
                addSectionCount(secLong, -removedSurf.size());
            }
            ConcurrentHashMap<Integer, ClientBlockDamage> removed = sections.remove(secLong);
            if (removedSurf != null || removed != null) {
                pendingDirtySections.remove(secLong);
            }
            if (removed == null) continue;
            boolean anyCollisionChanged = false;
            for (Map.Entry<Integer, ClientBlockDamage> entry : removed.entrySet()) {
                int localIdx = entry.getKey();
                int bx = baseX + (localIdx & 15);
                int by = baseY + ((localIdx >>> 4) & 15);
                int bz = baseZ + ((localIdx >>> 8) & 15);
                mutablePos.set(bx, by, bz);
                adjustAffectedSections(mutablePos, -1);
                if (entry.getValue().effectiveHalfMask >= 0) {
                    anyCollisionChanged = true;
                }
            }
            if (anyCollisionChanged && onCollisionChanged != null) {
                onCollisionChanged.accept(SectionPos.of(secLong));
            }
        }
    }

    /**
     * 客户端区块卸载时回收该区块所有 Section 的损伤快照与受影响计数，防止内存泄漏。
     * <p>
     * <b>调用线程：</b>客户端主线程。
     *
     * @param event 区块卸载事件
     */
    @SubscribeEvent
    public void onChunkUnload(ChunkEvent.Unload event) {
        if (!(event.getLevel() instanceof Level level) || !level.isClientSide()) return;
        clearChunk(level, event.getChunk().getPos());
    }

    /**
     * 客户端切换维度或退出世界时清空全部微体素状态表、红热贴片与网格 LRU 缓存。
     * <p>
     * 若卸载的并非当前活跃客户端世界（如虚拟预览世界），则跳过清理以免破坏主渲染世界缓存。
     * <p>
     * <b>调用线程：</b>客户端主线程。
     *
     * @param event 世界卸载事件
     */
    @SubscribeEvent
    public void onLevelUnload(LevelEvent.Unload event) {
        if (!event.getLevel().isClientSide()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.level != null && event.getLevel() != mc.level) return;
        clearAllState();
    }

    /** 客户端主线程退出世界时清理战损、渲染状态与待处理的物理碎片。 */
    void clearAllState() {
        if (physicsDebris) PhysicsDebris.unload(null);
        sections.clear();
        surfaceScorches.clear();
        affectedSectionCounts.clear();
        exposedNeighborFaces.clear();
        pendingDirtySections.clear();
        blastParticles.clear();
        debrisParticlesThisTick = 0;
        soundsInWindow = 0;
        soundWindowTick = -100;
        VoxelHeatOverlayRenderer.INSTANCE.clear();
        VoxelDeferredHeatRenderer.INSTANCE.clear();
        VoxelDamageMeshBuilder.clearCache();
    }

    private void markSectionDirtyForRebuild(long centerSecLong, BlockPos pos) {
        pendingDirtySections.add(centerSecLong);
        int lx = pos.getX() & 15;
        int ly = pos.getY() & 15;
        int lz = pos.getZ() & 15;
        if (lx == 0) pendingDirtySections.add(SectionPos.asLong((pos.getX() - 1) >> 4, pos.getY() >> 4, pos.getZ() >> 4));
        if (lx == 15) pendingDirtySections.add(SectionPos.asLong((pos.getX() + 1) >> 4, pos.getY() >> 4, pos.getZ() >> 4));
        if (ly == 0) pendingDirtySections.add(SectionPos.asLong(pos.getX() >> 4, (pos.getY() - 1) >> 4, pos.getZ() >> 4));
        if (ly == 15) pendingDirtySections.add(SectionPos.asLong(pos.getX() >> 4, (pos.getY() + 1) >> 4, pos.getZ() >> 4));
        if (lz == 0) pendingDirtySections.add(SectionPos.asLong(pos.getX() >> 4, pos.getY() >> 4, (pos.getZ() - 1) >> 4));
        if (lz == 15) pendingDirtySections.add(SectionPos.asLong(pos.getX() >> 4, pos.getY() >> 4, (pos.getZ() + 1) >> 4));
    }

    private void adjustAffectedSections(BlockPos pos, int delta) {
        long center = SectionPos.asLong(pos);
        addSectionCount(center, delta);
        boolean damagedAdded = delta > 0;
        for (Direction dir : DIRECTIONS) {
            int nx = pos.getX() + dir.getStepX();
            int ny = pos.getY() + dir.getStepY();
            int nz = pos.getZ() + dir.getStepZ();
            long adj = SectionPos.asLong(nx >> 4, ny >> 4, nz >> 4);
            if (adj != center) {
                addSectionCount(adj, delta);
            }
            // 更新邻块指向本受损块的面掩码（dir.getOpposite() 是邻块面向 pos 的面）
            int bit = 1 << dir.getOpposite().get3DDataValue();
            long neighborKey = BlockPos.asLong(nx, ny, nz);
            exposedNeighborFaces.compute(neighborKey, (k, old) -> {
                int cur = old != null ? old : 0;
                int next = damagedAdded ? (cur | bit) : (cur & ~bit);
                return next == 0 ? null : next;
            });
        }
    }

    private void addSectionCount(long sectionLong, int delta) {
        affectedSectionCounts.compute(sectionLong, (k, old) -> {
            int next = (old != null ? old : 0) + delta;
            return next <= 0 ? null : next;
        });
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
