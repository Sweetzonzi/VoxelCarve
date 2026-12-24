package io.github.sweetzonzi.voxel_carve.core;

import org.jetbrains.annotations.Nullable;

/**
 * 供 {@code PistonMovingBlockEntityMixin} 实现的内部搬运载体接口（放在 {@code core} 包下，避免直接引用 {@code mixin} 包）。
 * <p>
 * 用于在活塞推动或拉回的 {@code 2 tick} 过渡期内，将受损方块的 {@link BlockVoxelDamage} 快照暂存到移动块实体上，
 * 并在落位（{@code tick} 或 {@code finalTick}）时取出还原到目标坐标。
 */
public interface PistonDamageCarrier {

    /**
     * 将待迁移的微体素损伤快照附加到当前移动块实体上。
     *
     * @param damage 受损快照，传入 {@code null} 表示清除
     */
    void voxelCarve$setCarriedDamage(@Nullable BlockVoxelDamage damage);

    /**
     * 只读查看当前移动块实体携带的微体素损伤快照（不清除内部引用）。
     *
     * @return 携带的受损快照；未携带时返回 {@code null}
     */
    @Nullable BlockVoxelDamage voxelCarve$peekCarriedDamage();

    /**
     * 取出并清空当前移动块实体携带的微体素损伤快照，确保落位还原至多执行一次。
     *
     * @return 携带的受损快照；未携带或已被取走时返回 {@code null}
     */
    @Nullable BlockVoxelDamage voxelCarve$takeCarriedDamage();
}
