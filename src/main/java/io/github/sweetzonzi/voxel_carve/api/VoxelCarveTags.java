package io.github.sweetzonzi.voxel_carve.api;

import io.github.sweetzonzi.voxel_carve.VoxelCarve;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.block.Block;

/**
 * VoxelCarve 数据驱动方块标签（1.20.1 数据包路径 {@code data/voxel_carve/tags/blocks/}，支持 {@code /reload} 热重载）。
 * <p>
 * 配合服务端配置 {@code useBlockWhitelist} 控制全维度允许或禁止进行 {@code 16×16×16} 微体素雕刻的方块集合：
 * <ul>
 *     <li>默认（{@code useBlockWhitelist = false}，黑名单模式）：除 {@link #UNCARVABLE} 与原版不可破坏方块外，
 *         所有非空气、无方块实体且含实心碰撞体素的模型方块均允许雕刻；</li>
 *     <li>白名单模式（{@code useBlockWhitelist = true}）：仅同时位于 {@link #CARVABLE} 且不在 {@link #UNCARVABLE}
 *         中的方块允许雕刻。</li>
 * </ul>
 * <p>
 * <b>线程安全：</b>标签键本身不可变，{@code BlockState#is(TagKey)} 查询基于只读 {@code Holder} 集合，任意线程安全。
 */
public final class VoxelCarveTags {

    /**
     * 禁止微体素雕刻的方块黑名单标签（{@code #voxel_carve:uncarvable}）。
     * <p>
     * 命中该标签的方块无论处于黑名单模式还是白名单模式均不会被雕刻，优先级高于 {@link #CARVABLE}。
     */
    @SuppressWarnings("removal")
    public static final TagKey<Block> UNCARVABLE = TagKey.create(
        Registries.BLOCK,
        new ResourceLocation(VoxelCarve.MOD_ID, "uncarvable")
    );

    /**
     * 允许微体素雕刻的方块白名单标签（{@code #voxel_carve:carvable}）。
     * <p>
     * 仅在服务端配置 {@code useBlockWhitelist = true} 时生效；{@link #UNCARVABLE} 优先级始终高于本标签。
     */
    @SuppressWarnings("removal")
    public static final TagKey<Block> CARVABLE = TagKey.create(
        Registries.BLOCK,
        new ResourceLocation(VoxelCarve.MOD_ID, "carvable")
    );

    private VoxelCarveTags() {
    }
}
