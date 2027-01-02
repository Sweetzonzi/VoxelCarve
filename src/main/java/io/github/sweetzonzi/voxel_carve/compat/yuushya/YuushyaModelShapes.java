package io.github.sweetzonzi.voxel_carve.compat.yuushya;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import io.github.sweetzonzi.voxel_carve.compat.yuushya.YuushyaVoxelGrid.AddResult;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Direction.Axis;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 加载线程从 Yuushya 的公共 JAR 解析碰撞几何。缓存只在一轮扫描期间存活。 */
final class YuushyaModelShapes {
    // 精确坐标形状同时限制等价覆盖和互斥分区的数量，复杂模型使用 16³ 网格。
    private static final int MAX_BOXES = 16;
    private static final int MAX_PARTITIONS = 32;
    private static final double MAX_SURFACE_GAP = 0.5;
    private static final double[] CENTER = {8, 8, 8};

    final Map<ResourceLocation, Set<String>> clippedVariants = new HashMap<>();
    final Set<ResourceLocation> sheetBlocks = new HashSet<>();
    private final Path assets;
    private final Map<String, Model> models = new HashMap<>();
    private final Map<String, JsonObject> columnFiles = new HashMap<>();
    private final Map<BitSet, VoxelShape> grids = new HashMap<>();
    private final Map<String, VoxelShape> oriented = new HashMap<>();

    /**
     * 在加载线程设置资源根目录，服务端和客户端使用同一份文件。
     * @param assets 模组内的 assets/yuushya 目录
     */
    YuushyaModelShapes(Path assets) {
        this.assets = assets;
    }

    /**
     * 在加载线程检查整组变体。同一状态的随机候选必须在旋转后具有相同的碰撞实体和裁剪策略。
     * 任一状态无法确定唯一几何时，整个方块 ID 走常规破坏。
     * @param name 不含命名空间的方块路径
     * @param expected Yuushya 已声明的碰撞变体键
     * @return 每个变体对应的碰撞形状，空表表示不接管
     * @throws IOException 资源缺失或读取失败
     */
    Map<String, VoxelShape> resolve(String name, Set<String> expected) throws IOException {
        JsonObject states = read("blockstates", name);
        if (states.has("multipart") || !states.has("variants")) return Map.of();
        JsonObject variants = states.getAsJsonObject("variants");
        if (!variants.keySet().equals(expected)) return Map.of();
        Map<String, VoxelShape> result = new HashMap<>();
        Set<String> clipped = new HashSet<>();
        boolean sheets = false;
        for (var entry : variants.entrySet()) {
            JsonElement value = entry.getValue();
            Iterable<JsonElement> choices = value.isJsonArray() ? value.getAsJsonArray() : List.of(value);
            VoxelShape common = null;
            boolean clip = false;
            for (JsonElement choice : choices) {
                if (!choice.isJsonObject()) return Map.of();
                JsonObject ref = choice.getAsJsonObject();
                int x = turns(ref, "x");
                int y = turns(ref, "y");
                if (x < 0 || y < 0 || ref.has("z") || !ref.has("model")) return Map.of();
                String id = ref.get("model").getAsString();
                if (id.equals("yuushya:extra_building_material/fishtank/blank")
                    && entry.getKey().equals("xpos=middle,zpos=middle") && value.isJsonObject()
                    && (name.equals("fish_tank_a_middle") || name.equals("fish_tank_b_middle"))) {
                    common = Shapes.empty();
                    break;
                }
                Model model = elements(id, 0, null);
                boolean local = model.grid != null && model.grid.clip;
                if (model.grid != null && model.grid.hasBoundarySheet) sheets = true;
                String key = id + "/" + x + "/" + y;
                VoxelShape shape = oriented.computeIfAbsent(key, ignored -> model.bake(x, y, grids));
                if (shape.isEmpty()) return Map.of();
                if (common == null) {
                    common = shape;
                    clip = local;
                } else if (clip != local || Shapes.joinIsNotEmpty(common, shape, BooleanOp.NOT_SAME)) {
                    return Map.of();
                }
            }
            if (common == null) return Map.of();
            if (clip) {
                // 烘焙模型按属性名排序，碰撞表使用资源文件中的键序。
                String[] fields = entry.getKey().split(",");
                Arrays.sort(fields);
                clipped.add(String.join(",", fields));
            }
            result.put(entry.getKey(), common);
        }
        ResourceLocation id = ResourceLocation.fromNamespaceAndPath("yuushya", name);
        if (!clipped.isEmpty()) clippedVariants.put(id, Set.copyOf(clipped));
        if (sheets) sheetBlocks.add(id);
        return result;
    }

    /**
     * 加载线程按竖向三段结构的中段变体生成整列。各段共用朝向和外观，仅模板状态和
     * 有效模型与占位格的空交集允许无碰撞。其他占位形式或缺段结构整组回退。
     * @param name 注册为 tri_part 的方块路径
     * @param expected 碰撞表的完整变体键集合，不含含水属性
     * @return 各段局部形状，无法唯一配对时返回空表
     * @throws IOException 资源缺失或读取失败
     */
    Map<String, VoxelShape> resolveColumn(String name, Set<String> expected) throws IOException {
        JsonObject states = read("blockstates", name);
        if (states.has("multipart") || !states.has("variants")) return Map.of();
        JsonObject variants = states.getAsJsonObject("variants");
        if (!variants.keySet().equals(expected)) return Map.of();
        Map<String, VoxelShape> result = new HashMap<>();
        boolean sheets = false;
        for (String middle : expected) {
            if (!Arrays.asList(middle.split(",")).contains("pos=middle")) continue;
            if (!variants.get(middle).isJsonObject()) return Map.of();
            JsonObject ref = variants.getAsJsonObject(middle);
            int y = turns(ref, "y");
            if (turns(ref, "x") != 0 || y < 0 || ref.has("z") || !ref.has("model")) return Map.of();
            String id = ref.get("model").getAsString();
            for (String part : List.of("bottom", "middle", "top", "none")) {
                String key = middle.replace("pos=middle", "pos=" + part);
                if (!key.equals(middle)) {
                    JsonElement placeholder = variants.get(key);
                    if (placeholder == null || !placeholder.isJsonObject()
                        || !placeholder.getAsJsonObject().has("model")
                        || !"yuushya:extra_building_material/blank".equals(placeholder.getAsJsonObject().get("model").getAsString())) {
                        return Map.of();
                    }
                }
                if (part.equals("none")) {
                    result.put(key, Shapes.empty());
                    continue;
                }
                int offset = part.equals("bottom") ? -1 : part.equals("top") ? 1 : 0;
                Model model = elements(id, 0, new BlockPos(0, offset, 0));
                if (model.grid == null) return Map.of();
                sheets |= model.grid.hasBoundarySheet;
                var shape = oriented.computeIfAbsent(id + "#" + offset + "/" + y, ignored -> model.bake(0, y, grids));
                if (offset == 0 && shape.isEmpty()) return Map.of();
                result.put(key, shape);
            }
        }
        if (!result.keySet().equals(expected)) return Map.of();
        if (sheets) sheetBlocks.add(ResourceLocation.fromNamespaceAndPath("yuushya", name));
        return result;
    }

    /**
     * 加载线程从单一外观的中段模型生成整列外围切片。模型坐标和位图按同一个 Y 轴转角进入世界坐标。
     * @param name 通过竖向校验、只随朝向变化的方块路径
     * @return 各朝向下相对中段的非空侧格，缺少唯一模型时回退到竖向三段
     * @throws IOException 模型资源读取失败
     */
    Map<Direction, Map<BlockPos, VoxelShape>> resolveSides(String name) throws IOException {
        var variants = read("blockstates", name).getAsJsonObject("variants");
        var sides = new EnumMap<Direction, Map<BlockPos, VoxelShape>>(Direction.class);
        boolean sheets = false;
        for (Direction facing : Direction.Plane.HORIZONTAL) {
            var ref = variants.getAsJsonObject("facing=" + facing.getSerializedName() + ",pos=middle");
            if (ref == null) return Map.of();
            String id = ref.get("model").getAsString();
            int turns = turns(ref, "y");
            Rotation rotation = switch (turns) {
                case 1 -> Rotation.CLOCKWISE_90;
                case 2 -> Rotation.CLOCKWISE_180;
                case 3 -> Rotation.COUNTERCLOCKWISE_90;
                default -> Rotation.NONE;
            };
            Map<BlockPos, VoxelShape> pieces = new HashMap<>();
            for (var offset : BlockPos.betweenClosed(-1, -1, -1, 1, 1, 1)) {
                if (offset.getX() == 0 && offset.getZ() == 0) continue;
                Model model = elements(id, 0, offset);
                if (model.grid == null) return Map.of();
                var shape = model.bake(0, turns, grids);
                if (shape.isEmpty()) continue;
                sheets |= model.grid.hasBoundarySheet;
                pieces.put(offset.rotate(rotation).immutable(), shape);
            }
            if (pieces.isEmpty()) return Map.of();
            sides.put(facing, Map.copyOf(pieces));
        }
        if (sheets) sheetBlocks.add(ResourceLocation.fromNamespaceAndPath("yuushya", name));
        return Map.copyOf(sides);
    }

    /**
     * 加载线程沿模型父链查找元素，子模型自身的元素列表具有优先权。
     * @param id 带命名空间的模型 ID
     * @param depth 父链深度，超过 32 层视为异常资源
     * @param offset 相对中段的模型格坐标，空值表示普通模型按越界范围判定
     * @return 解析后的模型，无法接管时返回空模型
     * @throws IOException 文件读取失败
     */
    private Model elements(String id, int depth, BlockPos offset) throws IOException {
        String key = offset == null ? id : id + "#" + offset.asLong();
        Model cached = models.get(key);
        if (cached != null) return cached;
        ResourceLocation location = ResourceLocation.parse(id);
        if (depth > 32 || !location.getNamespace().equals("yuushya")) return Model.EMPTY;
        JsonObject model = columnFiles.get(id);
        if (model == null) {
            model = read("models", location.getPath());
            if (offset != null) columnFiles.put(id, model);
        }
        Model result;
        if (model.has("loader")) {
            result = Model.EMPTY;
        } else if (!model.has("elements")) {
            result = model.has("parent") ? elements(model.get("parent").getAsString(), depth + 1, offset) : Model.EMPTY;
        } else {
            result = parse(model.getAsJsonArray("elements"), offset != null, offset == null ? BlockPos.ZERO : offset);
        }
        models.put(key, result);
        return result;
    }

    /**
     * 加载线程解析整份模型。超过折回范围时从首个元素按本格交集重算，避免前面的装饰条残留在边界。
     * @param elements 模型 JSON 的元素列表，坐标单位为 1/16 格
     * @param clip 为 true 时所有元素只取本格内的部分，共用一张 16³ 网格
     * @param offset 相对中段的格坐标，元素两端和旋转中心使用相同的平移量
     * @return 实体和薄面的并集，元素退化为线、点或旋转不支持时返回空模型
     */
    private static Model parse(JsonArray elements, boolean clip, BlockPos offset) {
        List<AABB> boxes = new ArrayList<>();
        List<AABB> planes = new ArrayList<>();
        YuushyaVoxelGrid grid = clip ? new YuushyaVoxelGrid(true) : null;
        for (JsonElement item : elements) {
            JsonObject element = item.getAsJsonObject();
            double[] a = vector(element, "from", offset);
            double[] b = vector(element, "to", offset);
            if (element.has("rotation")) {
                JsonObject rotation = element.getAsJsonObject("rotation");
                int axis = switch (rotation.get("axis").getAsString()) {
                    case "x" -> 0;
                    case "y" -> 1;
                    case "z" -> 2;
                    default -> -1;
                };
                if (axis < 0 || rotation.has("rescale") && rotation.get("rescale").getAsBoolean()) return Model.EMPTY;
                double[] pivot = vector(rotation, "origin", offset);
                int n = turns(rotation, "angle");
                if (n < 0) {
                    double angle = rotation.get("angle").getAsDouble();
                    if (Math.abs(angle) != 22.5 && Math.abs(angle) != 45) return Model.EMPTY;
                    if (grid == null) grid = new YuushyaVoxelGrid(false);
                    AddResult result = grid.add(new AABB(a[0], a[1], a[2], b[0], b[1], b[2]), axis, pivot, angle);
                    if (result == AddResult.NEEDS_CLIPPING) return parse(elements, true, offset);
                    if (result == AddResult.INVALID) return Model.EMPTY;
                    continue;
                }
                rotate(a, pivot, axis, n);
                rotate(b, pivot, axis, n);
            }
            if (clip) {
                if (!clipBounds(a, b)) continue;
            } else if (!foldBounds(a, b)) {
                return parse(elements, true, offset);
            }
            AABB box = new AABB(a[0], a[1], a[2], b[0], b[1], b[2]);
            if (box.getXsize() == 0 || box.getYsize() == 0 || box.getZsize() == 0) planes.add(box);
            else boxes.add(box);
        }
        if (!attachExactPlanes(boxes, planes)) return Model.EMPTY;
        if (grid == null && planes.isEmpty()) return new Model(boxes, null);
        if (grid == null) grid = new YuushyaVoxelGrid(false);
        for (AABB box : boxes) {
            if (grid.add(box, 0, CENTER, 0) != AddResult.OK) return Model.EMPTY;
        }
        for (AABB plane : planes) {
            int normal = plane.getXsize() == 0 ? 0 : plane.getYsize() == 0 ? 1 : 2;
            if (grid.add(plane, normal, CENTER, 0) != AddResult.OK) return Model.EMPTY;
        }
        return new Model(List.of(), grid);
    }

    /**
     * 加载线程求轴对齐元素与本格的交集。零厚度轴可落在边界，实体轴必须保留正长度。
     * @param a 旋转后的一端，写入交集下界，单位为 1/16 格
     * @param b 旋转后的另一端，写入交集上界，单位为 1/16 格
     * @return 整个元素在格外或实体仅与边界相切时返回 false
     */
    private static boolean clipBounds(double[] a, double[] b) {
        for (int i = 0; i < 3; i++) {
            double lo = Math.min(a[i], b[i]);
            double hi = Math.max(a[i], b[i]);
            a[i] = Math.max(lo, 0);
            b[i] = Math.min(hi, 16);
            if (a[i] > b[i] || a[i] == b[i] && lo != hi) return false;
        }
        return true;
    }

    /**
     * 加载线程按轴压回越界的轴对齐元素。实体占据对应的最外层体素，贴面法轴保持零厚度，
     * 供精确补厚或单层体素化使用。未越界的轴保留模型坐标。
     * @param a 旋转后的一端，写入归一化下界，单位为 1/16 格
     * @param b 旋转后的另一端，写入归一化上界，单位为 1/16 格
     * @return 任一轴越界超过两像素时返回 false
     */
    private static boolean foldBounds(double[] a, double[] b) {
        for (int i = 0; i < 3; i++) {
            double lo = Math.min(a[i], b[i]);
            double hi = Math.max(a[i], b[i]);
            if (!YuushyaVoxelGrid.fits(lo, hi)) return false;
            if (lo == hi) {
                a[i] = b[i] = Math.clamp(lo, 0, 16);
            } else {
                a[i] = Math.clamp(lo, 0, hi > 16 ? 15 : 16);
                b[i] = Math.clamp(hi, lo < 0 ? 1 : 0, 16);
            }
        }
        return true;
    }

    /**
     * 加载线程将零厚度贴面连接到完整覆盖投影的最近实体。间距上限为半个模型像素，
     * 支撑只取有厚度的模型元素，避免多层贴面相互支撑。实体内部的贴面已占用对应体素。
     * @param boxes 模型实体盒，按需追加从支撑表面到贴面的薄盒，单位为 1/16 格
     * @param planes 零厚度元素，单位为 1/16 格。处理后只保留需要独立体素化的薄面
     * @return 遇到退化的线或点时返回 false，调用方丢弃整个模型
     */
    private static boolean attachExactPlanes(List<AABB> boxes, List<AABB> planes) {
        int solidCount = boxes.size();
        for (var it = planes.iterator(); it.hasNext();) {
            AABB plane = it.next();
            Axis normal = plane.getXsize() == 0 ? Axis.X : plane.getYsize() == 0 ? Axis.Y : Axis.Z;
            Axis u = normal == Axis.X ? Axis.Y : Axis.X;
            Axis v = normal == Axis.Z ? Axis.Y : Axis.Z;
            if (plane.min(u) == plane.max(u) || plane.min(v) == plane.max(v)) return false;

            double position = plane.min(normal);
            double offset = Double.POSITIVE_INFINITY;
            for (int i = 0; i < solidCount; i++) {
                AABB solid = boxes.get(i);
                if (solid.min(u) > plane.min(u) || solid.max(u) < plane.max(u)
                    || solid.min(v) > plane.min(v) || solid.max(v) < plane.max(v)) continue;
                double gap = Math.clamp(position, solid.min(normal), solid.max(normal)) - position;
                if (Math.abs(gap) < Math.abs(offset)) offset = gap;
                if (offset == 0) break;
            }
            if (Math.abs(offset) > MAX_SURFACE_GAP) continue;
            it.remove();
            if (offset != 0) {
                boxes.add(plane.expandTowards(normal == Axis.X ? offset : 0,
                    normal == Axis.Y ? offset : 0, normal == Axis.Z ? offset : 0));
            }
        }
        return true;
    }

    /** 加载线程按状态生成轴对齐盒或体素网格对应的碰撞形状。 */
    private record Model(List<AABB> boxes, YuushyaVoxelGrid grid) {
        private static final Model EMPTY = new Model(List.of(), null);

        /**
         * 加载线程按方块状态的 X、Y 顺序绕中心旋转。直角模型在精确盒预算内保留非整数坐标，
         * 超出预算时从模型坐标生成材料网格，由网格执行一次状态旋转。
         * @param x 绕 X 轴的顺时针四分之一圈数，范围 0 到 3
         * @param y 绕 Y 轴的顺时针四分之一圈数，范围 0 到 3
         * @param grids 按最终体素位图共享的形状缓存
         * @return 精确形状或网格形状，无法表示有效材料时返回空形状
         */
        private VoxelShape bake(int x, int y, Map<BitSet, VoxelShape> grids) {
            if (grid != null) return grid.bake(x, y, grids);
            VoxelShape shape = Shapes.empty();
            for (AABB box : boxes) {
                double[] a = {box.minX, box.minY, box.minZ};
                double[] b = {box.maxX, box.maxY, box.maxZ};
                rotate(a, CENTER, 0, -x);
                rotate(b, CENTER, 0, -x);
                rotate(a, CENTER, 1, -y);
                rotate(b, CENTER, 1, -y);
                AABB world = new AABB(a[0] / 16, a[1] / 16, a[2] / 16, b[0] / 16, b[1] / 16, b[2] / 16);
                shape = Shapes.joinUnoptimized(shape, Shapes.create(world), BooleanOp.OR);
            }
            VoxelShape merged = shape.optimize();
            int partitions = merged.toAabbs().size();
            if (partitions <= MAX_PARTITIONS && Math.min(boxes.size(), partitions) <= MAX_BOXES) return merged;
            var fallback = new YuushyaVoxelGrid(false);
            for (AABB box : boxes) {
                if (fallback.add(box, 0, CENTER, 0) != AddResult.OK) return Shapes.empty();
            }
            return fallback.bake(x, y, grids);
        }
    }

    /**
     * 加载线程从模组资源目录读取 JSON。
     * @param folder 模型或方块状态目录
     * @param path 模组内的相对资源路径
     * @return 根对象，格式错误由调用方按方块处理
     * @throws IOException 文件不可读
     */
    private JsonObject read(String folder, String path) throws IOException {
        Path root = assets.resolve(folder);
        Path file = root.resolve(path + ".json").normalize();
        if (!file.startsWith(root)) throw new IOException("Invalid resource path " + path);
        try (Reader reader = Files.newBufferedReader(file)) {
            return JsonParser.parseReader(reader).getAsJsonObject();
        }
    }

    /**
     * 加载线程校验三维坐标。
     * @param json 元素或旋转配置
     * @param field 坐标字段名
     * @param offset 目标格相对模型原点的偏移，单位为格
     * @return 三个有限数，单位为 1/16 格
     */
    private static double[] vector(JsonObject json, String field, BlockPos offset) {
        var values = json.getAsJsonArray(field);
        if (values.size() != 3) throw new JsonParseException(field);
        double[] result = new double[3];
        for (int i = 0; i < 3; i++) {
            result[i] = values.get(i).getAsDouble();
            if (!Double.isFinite(result[i])) throw new JsonParseException(field);
        }
        result[0] -= offset.getX() * 16;
        result[1] -= offset.getY() * 16;
        result[2] -= offset.getZ() * 16;
        return result;
    }

    /**
     * 加载线程将角度规范化为整直角，保留小数直至整除判定。
     * @param json 旋转配置
     * @param field 角度字段，单位为度
     * @return 0 到 3 表示四分之一圈数，缺省为 0，非直角倍数返回 -1
     */
    private static int turns(JsonObject json, String field) {
        double degrees = json.has(field) ? json.get(field).getAsDouble() : 0;
        return degrees % 90 == 0 ? Math.floorMod((int) (degrees % 360 / 90), 4) : -1;
    }

    /**
     * 加载线程用坐标置换完成右手系旋转，避免三角函数误差。
     * @param point 待就地旋转的顶点，单位为 1/16 格
     * @param pivot 旋转中心，与顶点同单位
     * @param axis X、Y、Z 分别为 0、1、2
     * @param turns 有符号四分之一圈数
     */
    private static void rotate(double[] point, double[] pivot, int axis, int turns) {
        int u = (axis + 1) % 3;
        int v = (axis + 2) % 3;
        for (int i = Math.floorMod(turns, 4); i > 0; i--) {
            double oldU = point[u] - pivot[u];
            point[u] = pivot[u] - (point[v] - pivot[v]);
            point[v] = pivot[v] + oldU;
        }
    }
}
