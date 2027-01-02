package io.github.sweetzonzi.voxel_carve.compat.yuushya;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.AbstractPackResources;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.PackSelectionConfig;
import net.minecraft.server.packs.repository.BuiltInPackSource;
import net.minecraft.server.packs.repository.Pack;
import net.minecraft.server.packs.repository.PackCompatibility;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.resources.IoSupplier;
import net.minecraft.world.flag.FeatureFlagSet;
import net.neoforged.neoforge.event.AddPackFindersEvent;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** 只提供一个可叠加的方块标签，专用服务器和单人存档共用，不写入世界目录。 */
public final class YuushyaExclusionPack extends AbstractPackResources {
    private static final ResourceLocation TAG = ResourceLocation.fromNamespaceAndPath("voxel_carve", "tags/block/uncarvable.json");
    private final byte[] data;

    /**
     * 资源加载线程将几何筛选结果固定为有序的标签快照。
     * @param location 内置包标识
     * @param excluded 不参与微体素战损的装饰方块
     */
    private YuushyaExclusionPack(PackLocationInfo location, Set<ResourceLocation> excluded) {
        super(location);
        JsonArray entries = new JsonArray();
        excluded.stream().sorted().forEach(id -> entries.add(id.toString()));
        JsonObject tag = new JsonObject();
        tag.addProperty("replace", false);
        tag.add("values", entries);
        data = tag.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 加载线程注册常驻的低优先级数据包，保留用户数据包的配置权。
     * @param event 数据包发现事件，客户端资源发现时跳过
     */
    public static void register(AddPackFindersEvent event) {
        if (event.getPackType() != PackType.SERVER_DATA) return;
        event.addRepositorySource(output -> {
            Set<ResourceLocation> excluded = YuushyaCompat.excluded();
            if (excluded.isEmpty()) return;
            var title = Component.literal("VoxelCarve - Yuushya");
            var location = new PackLocationInfo("voxel_breach:yuushya", title, PackSource.BUILT_IN, Optional.empty());
            output.accept(new Pack(location, BuiltInPackSource.fixedResources(new YuushyaExclusionPack(location, excluded)),
                new Pack.Metadata(title, PackCompatibility.COMPATIBLE, FeatureFlagSet.of(), List.of(), true),
                new PackSelectionConfig(true, Pack.Position.BOTTOM, true)));
        });
    }

    /**
     * 资源读取线程查询根文件。
     * @param parts 根目录相对路径
     * @return 元数据由包描述直接提供，根文件为空
     */
    @Override
    public @Nullable IoSupplier<InputStream> getRootResource(String... parts) {
        return null;
    }

    /**
     * 资源读取线程按名称查询。
     * @param type 资源种类
     * @param id 目标文件
     * @return 标签数据流工厂，其他资源返回空引用
     */
    @Override
    public @Nullable IoSupplier<InputStream> getResource(PackType type, ResourceLocation id) {
        return type == PackType.SERVER_DATA && TAG.equals(id) ? () -> new ByteArrayInputStream(data) : null;
    }

    /**
     * 资源读取线程枚举标签目录。
     * @param type 资源种类
     * @param namespace 命名空间
     * @param path 相对目录
     * @param output 文件接收器
     */
    @Override
    public void listResources(PackType type, String namespace, String path, ResourceOutput output) {
        if (type == PackType.SERVER_DATA && TAG.getNamespace().equals(namespace)
            && (path.isEmpty() || TAG.getPath().startsWith(path + "/"))) {
            output.accept(TAG, () -> new ByteArrayInputStream(data));
        }
    }

    /**
     * 资源读取线程枚举命名空间。
     * @param type 资源种类
     * @return 数据端的标签命名空间，客户端资源为空集
     */
    @Override
    public Set<String> getNamespaces(PackType type) {
        return type == PackType.SERVER_DATA ? Set.of(TAG.getNamespace()) : Set.of();
    }

    /** 资源卸载线程关闭内存包，无外部句柄。 */
    @Override
    public void close() {}
}
