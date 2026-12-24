package io.github.sweetzonzi.voxel_carve.api.async;

import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.NotNull;

/**
 * 微体素破坏脏 Section 订阅监听接口，通过 {@link VoxelCarveCollector#registerListener(VoxelDamageListener)} 注册。
 * <p>
 * 供独立物理引擎（如 Spark-Core 的 Bullet 物理地形）或外部缓存系统订阅：
 * <ul>
 *     <li>服务端微体素空洞变化时，通知同步 {@code syncedMainHoles} 并清空对应 Section 的本地叠加缓存；</li>
 *     <li>双端 {@code 2×2×2} 半格碰撞掩码实际变化时，通知重建地形刚体碰撞形状。</li>
 * </ul>
 * <p>
 * <b>线程安全契约：</b>
 * <ul>
 *     <li>{@link #onServerSectionDamageChanged} 与 {@link #onServerSectionCollisionChanged}
 *         始终在<b>服务端主线程</b>回调；</li>
 *     <li>{@link #onClientSectionCollisionChanged} 始终在<b>客户端主线程</b>回调；</li>
 *     <li>回调实现应尽量轻量化（例如仅记录脏 {@link SectionPos} 队列），避免阻塞主线程 tick 或再次重入修改世界。</li>
 * </ul>
 *
 * <h2>使用示例</h2>
 * <pre>{@code
 * VoxelCarveCollector.registerListener(new VoxelDamageListener() {
 *     @Override
 *     public void onServerSectionDamageChanged(ServerLevel level, SectionPos sectionPos) {
 *         dirtyVoxelSections.add(sectionPos.asLong());
 *     }
 *
 *     @Override
 *     public void onServerSectionCollisionChanged(ServerLevel level, SectionPos sectionPos) {
 *         dirtyPhysicsCollisionSections.add(sectionPos.asLong());
 *     }
 * });
 * }</pre>
 */
public interface VoxelDamageListener {

    /**
     * 服务端主线程中指定 Section 的微体素空洞发生任意变动（雕刻、异步合入、渐进恢复、方块替换或破坏）时调用。
     * <p>
     * <b>调用线程：</b>服务端主线程。
     *
     * @param level      发生变动的服务端世界（不可为 {@code null}）
     * @param sectionPos 受影响的 Section 坐标（不可为 {@code null}）
     */
    default void onServerSectionDamageChanged(@NotNull ServerLevel level, @NotNull SectionPos sectionPos) {
    }

    /**
     * 服务端主线程中指定 Section 内至少一个方块的 {@code 2×2×2} 半格碰撞掩码发生实际变动时调用。
     * <p>
     * 仅在碰撞形状确实改变时触发（微体素小缺口未跨过半格阈值时不会误触发），适合直接驱动物理地形刚体重建。
     * <p>
     * <b>调用线程：</b>服务端主线程。
     *
     * @param level      发生变动的服务端世界（不可为 {@code null}）
     * @param sectionPos 受影响的 Section 坐标（不可为 {@code null}）
     */
    default void onServerSectionCollisionChanged(@NotNull ServerLevel level, @NotNull SectionPos sectionPos) {
    }

    /**
     * 客户端主线程中指定 Section 内至少一个方块的 {@code 2×2×2} 半格碰撞掩码发生实际变动时调用。
     * <p>
     * <b>调用线程：</b>客户端主线程。
     *
     * @param level      发生变动的客户端世界（不可为 {@code null}）
     * @param sectionPos 受影响的 Section 坐标（不可为 {@code null}）
     */
    default void onClientSectionCollisionChanged(@NotNull Level level, @NotNull SectionPos sectionPos) {
    }
}
