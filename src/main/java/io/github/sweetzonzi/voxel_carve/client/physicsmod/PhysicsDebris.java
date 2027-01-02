package io.github.sweetzonzi.voxel_carve.client.physicsmod;

import io.github.sweetzonzi.voxel_carve.client.ClientVoxelDamage;
import io.github.sweetzonzi.voxel_carve.config.VoxelCarveClientConfig;
import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelSolidMaskCache;
import io.github.sweetzonzi.voxel_carve.network.VoxelCarveReplay;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/** 客户端主线程在物理更新与战损包之间暂存重放输入，按物理更新携带的消失前状态取材。 */
public final class PhysicsDebris {
    private static final int LIMIT_PER_BLOCK = 12;
    private static final Long2ObjectOpenHashMap<Pending> pending = new Long2ObjectOpenHashMap<>();
    private static int budget = tickLimit();
    private static int tick;

    private PhysicsDebris() {}

    /** 客户端主线程保存同一位置已按网络顺序到达的操作。 */
    private static final class Pending {
        final long[] prior;
        final List<Step> steps = new ArrayList<>(1);
        int until;
        boolean finished;

        /**
         * 客户端主线程保存上一次可见的战损基底。
         * @param prior 只读空洞快照，空值表示尚未受损
         */
        Pending(long @Nullable [] prior) {
            this.prior = prior;
        }

        /**
         * 客户端主线程从最后一次有效战损开始重放，仅读取共享位图。
         * @param pos 方块世界坐标
         * @param solid 消失前的实心位图
         * @return 合并后的空洞，未挖除材料时返回空值
         */
        long @Nullable [] replay(BlockPos pos, long[] solid) {
            long[] holes = prior;
            for (var step : steps) {
                var delta = step.replay.delta(step.index, pos, solid, holes);
                if (delta == null) continue;
                if (holes == null) holes = steps.size() == 1 ? delta : delta.clone();
                else {
                    if (holes == prior) holes = prior.clone();
                    for (int i = 0; i < delta.length; i++) holes[i] |= delta[i];
                }
                DebrisHeat.rememberCut(pos, solid, holes, delta, step.replay);
            }
            return holes;
        }
    }

    private record Step(VoxelCarveReplay replay, int index) {}

    /**
     * 客户端主线程保留终态操作，以及因方块已变为空气而未能立即重放的前序操作。
     * @param pos 当前格坐标，可传可变游标
     * @param prior 本轮操作前的空洞，可为空
     * @param replay 本次雕刻参数
     * @param index 当前格在目标列表中的下标
     * @param collapse 当前操作是否导致坍塌
     */
    public static void capture(BlockPos pos, long @Nullable [] prior, VoxelCarveReplay replay, int index, boolean collapse) {
        long key = pos.asLong();
        var p = pending.get(key);
        if (p == null || p.finished) {
            p = new Pending(prior);
            pending.put(key, p);
        }
        p.steps.add(new Step(replay, index));
        p.finished = collapse;
        p.until = tick + 3;
    }

    /**
     * 客户端主线程记录清除时的几何。完全挖空使用全空洞位图抑制整格碎块。
     * @param pos 消失的方块位置
     * @param holes 清除前的空洞，未受损时为空
     * @param exhausted 是否已无剩余材料
     */
    public static void clear(BlockPos pos, long @Nullable [] holes, boolean exhausted) {
        long key = pos.asLong();
        var p = pending.get(key);
        if (exhausted) {
            p = new Pending(VoxelBitMath.FULL_BLOCK_MASK);
        } else if (p == null || p.finished) {
            if (holes == null) return;
            p = new Pending(holes);
        }
        p.finished = true;
        p.until = tick + 3;
        pending.put(key, p);
    }

    /**
     * 客户端主线程在游戏刻边界读取本地碎块上限。
     * @return 当刻可生成的刚体数，配置未加载时使用默认值
     */
    private static int tickLimit() {
        var limit = VoxelCarveClientConfig.MAX_PHYSICS_FRAGMENTS_PER_TICK;
        return VoxelCarveClientConfig.SPEC.isLoaded() ? limit.get() : limit.getDefault();
    }

    /** 客户端主线程按游戏刻重置配额，清理到期的战损与热量记录。 */
    public static void nextTick() {
        tick++;
        DebrisHeat.nextTick();
        budget = tickLimit();
        if (!pending.isEmpty()) pending.values().removeIf(p -> tick > p.until);
    }

    /**
     * 客户端主线程释放卸载区块的重放数据。
     * @param chunk 卸载区块，退出世界时为空
     */
    public static void unload(@Nullable ChunkPos chunk) {
        DebrisHeat.unload(chunk);
        if (chunk == null) {
            pending.clear();
            budget = tickLimit();
        } else if (!pending.isEmpty()) {
            pending.keySet().removeIf((long key) -> (BlockPos.getX(key) >> 4) == chunk.x && (BlockPos.getZ(key) >> 4) == chunk.z);
        }
    }

    /**
     * 客户端主线程优先等待进行中的雕刻操作结束。原版爆炸包明确列出的整格破坏可在本帧生成碎块。
     * @param pos 世界坐标
     * @return 战损终态已到达或本格已由爆炸直接摧毁时为真
     */
    public static boolean ready(BlockPos pos) {
        var p = pending.get(pos.asLong());
        return p != null ? p.finished : DebrisHeat.hasDirectBlast(pos);
    }

    /**
     * 客户端主线程消费一次物理更新对应的战损，普通挖掘使用当前空洞。
     * @param pos 消失方块的坐标
     * @param state 消失前的方块状态
     * @return 只读空洞位图，未受损时为空
     */
    public static long @Nullable [] takeHoles(BlockPos pos, BlockState state) {
        var p = pending.remove(pos.asLong());
        if (p != null) return p.replay(pos, VoxelSolidMaskCache.getMask(state));
        var live = ClientVoxelDamage.INSTANCE.get(pos);
        return live == null ? null : live.holes;
    }

    /**
     * 客户端主线程按本批待处理的受损格数平分可用刚体，较小残块用不完的份额留给后续方块。
     * @param random 客户端世界提供的碎块切分随机源
     * @param state 消失前的完整方块状态
     * @param holes 最后可见的只读空洞位图
     * @param pending 本批待处理的受损格数，包含当前格，至少为 1
     * @param available 物理模组剩余对象预算，非正数表示耗尽
     * @return 按体积排序的碎片列表，预算耗尽时为空列表，完整方块返回空值以保留物理模组的破裂效果
     */
    public static @Nullable List<int[]> fragments(RandomSource random, BlockState state, long[] holes,
                                                   int pending, int available) {
        var solid = VoxelSolidMaskCache.get(state);
        int limit = Math.min(LIMIT_PER_BLOCK, (Math.min(available, budget) + pending - 1) / pending);
        var pieces = VoxelFragments.split(solid.mask, solid.solidCount, holes, limit, random);
        if (pieces == null) return null;
        budget -= pieces.size();
        return pieces;
    }
}
