package io.github.sweetzonzi.voxel_carve.compat.yuushya;

import com.google.gson.JsonParser;
import com.yuushya.collision.CollisionFileReader;
import com.yuushya.registries.YuushyaRegistries;
import io.github.sweetzonzi.voxel_carve.VoxelCarve;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraftforge.fml.ModList;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** 双端共用的装饰方块形状。Yuushya 在注册和世界启动时都会装载碰撞表。 */
public final class YuushyaCompat {
    private static final Set<String> GROUPS = Set.of("furniture", "catering", "electrical_appliance", "lighting", "store",
        "fabric", "signs", "living_being", "traffic", "infrastructure", "item");
    private static volatile Map<String, Map<String, VoxelShape>> shapes;
    private static volatile Set<ResourceLocation> excluded = Set.of();
    private static volatile Map<ResourceLocation, Set<String>> clipped = Map.of();
    private static volatile Set<ResourceLocation> sheetBlocks = Set.of();
    private static volatile Set<ResourceLocation> columns = Set.of();
    private static volatile Set<ResourceLocation> coarse = Set.of();

    private YuushyaCompat() {}

    /**
     * 加载线程首次解析完整变体，服务端主线程重读时复用结果。按 ID 写回独立映射，
     * 避免原地编辑多个 children 共用的变体表。
     */
    public static void onCollisionLoad() {
        var collisions = CollisionFileReader.getCollisionMap();
        if (shapes == null) {
            long start = System.nanoTime();
            var file = ModList.get().getModFileById("yuushya").getFile();
            var models = new YuushyaModelShapes(file.findResource("assets", "yuushya"));
            Map<String, Map<String, VoxelShape>> accepted = new HashMap<>();
            Set<ResourceLocation> rejected = new HashSet<>();
            Set<ResourceLocation> singleBoxes = new HashSet<>();
            Set<ResourceLocation> split = new HashSet<>();
            int noCollision = 0;
            int invalid = 0;
            for (ResourceLocation id : decorations(file.findResource("data", "yuushya", "tags", "blocks", "groups"))) {
                var block = YuushyaRegistries.BlockALL.get(id.getPath());
                if (block == null) continue;
                var original = collisions.get(id.toString());
                if (block.properties == null || !block.properties.hasCollision) {
                    noCollision++;
                } else if (original != null && !original.isEmpty() && original.values().stream().noneMatch(VoxelShape::isEmpty)) {
                    try {
                        boolean column = block.blockstate != null && "tri_part".equals(block.blockstate.kit);
                        var variants = column ? models.resolveColumn(id.getPath(), original.keySet())
                            : models.resolve(id.getPath(), original.keySet());
                        if (!variants.isEmpty()) {
                            accepted.put(id.toString(), variants);
                            if (column) {
                                split.add(id);
                                var source = YuushyaPartBlock.Source.find(id);
                                if (source != null) source.load(models);
                            }
                            continue;
                        }
                    } catch (IOException | RuntimeException e) {
                        invalid++;
                        VoxelCarve.LOGGER.debug("Cannot resolve Yuushya model {}", id, e);
                    }
                    if (original.values().stream().allMatch(shape -> shape.toAabbs().size() == 1)) singleBoxes.add(id);
                }
                rejected.add(id);
            }
            excluded = Set.copyOf(rejected);
            coarse = Set.copyOf(singleBoxes);
            columns = Set.copyOf(split);
            clipped = Map.copyOf(models.clippedVariants);
            sheetBlocks = Set.copyOf(models.sheetBlocks);
            shapes = Map.copyOf(accepted);
            VoxelCarve.LOGGER.info("Yuushya shapes: {} supported, {} whole blocks ({} without collision, {} single-box, {} read errors) in {} ms",
                shapes.size(), excluded.size(), noCollision, coarse.size(), invalid, (System.nanoTime() - start) / 1_000_000);
        }
        collisions.putAll(shapes);
    }

    /**
     * 加载线程从模组内置分组读取装饰物范围，物品栏分类与方块标签可能不同。
     * @param directory Yuushya 方块标签组所在目录
     * @return 可识别的装饰方块 ID，缺失组不参与适配
     */
    private static Set<ResourceLocation> decorations(Path directory) {
        Set<ResourceLocation> ids = new HashSet<>();
        for (String group : GROUPS) {
            try (var reader = Files.newBufferedReader(directory.resolve(group + ".json"))) {
                for (var entry : JsonParser.parseReader(reader).getAsJsonObject().getAsJsonArray("values")) {
                    String key = entry.isJsonObject() ? entry.getAsJsonObject().get("id").getAsString() : entry.getAsString();
                    var id = ResourceLocation.tryParse(key);
                    if (id != null && id.getNamespace().equals("yuushya")) ids.add(id);
                }
            } catch (IOException | RuntimeException e) {
                VoxelCarve.LOGGER.warn("Cannot read Yuushya decoration group {}", group, e);
            }
        }
        return ids;
    }

    /**
     * 模型烘焙线程和服务端主线程读取通过整列校验的竖向三段装饰物。
     * @return 需要将中段模型分配给三个实际占位格的方块 ID，不含普通跨格家具
     */
    public static Set<ResourceLocation> columns() {
        return columns;
    }

    /**
     * 模型烘焙线程和服务端主线程查询使用本格裁剪的装饰物。
     * @param id 方块注册名
     * @return 通过整组校验且使用本格裁剪的变体键，不含含水属性，未接管时为空
     */
    public static Set<String> clippedVariants(ResourceLocation id) {
        return clipped.getOrDefault(id, Set.of());
    }

    /**
     * 模型烘焙线程检查是否含有位于两层体素交界处的独立薄面。
     * @param id 方块注册名
     * @return 至少一个已接管的变体需要双面破口采样时为 true
     */
    public static boolean hasBoundarySheet(ResourceLocation id) {
        return sheetBlocks.contains(id);
    }

    /**
     * 资源加载线程读取不可雕刻名单。
     * @return 装饰物回退集合，未加载兼容时为空
     */
    static Set<ResourceLocation> excluded() {
        return excluded;
    }

    /**
     * 客户端主线程判断贴花是否附着在按单盒判定的装饰物上。
     * @param level 当前世界
     * @param pos 粒子绑定的确切方块坐标
     * @return 仅粗碰撞且走整块破坏的装饰物隐藏贴花
     */
    public static boolean suppressDecal(BlockGetter level, BlockPos pos) {
        return !coarse.isEmpty() && coarse.contains(BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()));
    }
}
