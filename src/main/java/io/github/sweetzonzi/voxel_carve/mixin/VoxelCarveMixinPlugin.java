package io.github.sweetzonzi.voxel_carve.mixin;

import net.minecraftforge.fml.loading.LoadingModList;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * VoxelCarve Mixin 配置插件：按需启用可选第三方平台兼容 Mixin。
 * <p>
 * 当目标平台模组（如 {@code valkyrienskies}）未安装时，跳过对应 {@code compat.*} Mixin 的加载与注入，
 * 保证无目标模组环境下零硬依赖且无缺失类警告。
 */
public final class VoxelCarveMixinPlugin implements IMixinConfigPlugin {

    private static final String VS2_COMPAT_PREFIX = "io.github.sweetzonzi.voxel_carve.mixin.compat.vs2.";

    private boolean vs2Loaded;
    private boolean physicsModLoaded;
    private boolean yuushyaLoaded;

    /**
     * 加载线程记录 Forge 扫描到的可选模组。
     * @param mixinPackage 当前 Mixin 配置的包名
     */
    @Override
    public void onLoad(String mixinPackage) {
        LoadingModList modList = LoadingModList.get();
        this.physicsModLoaded = modList != null && modList.getModFileById("physicsmod") != null;
        this.yuushyaLoaded = modList != null && modList.getModFileById("yuushya") != null;
        this.vs2Loaded = modList != null && modList.getModFileById("valkyrienskies") != null;
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    /**
     * 加载线程按模组 ID 筛选可选集成，避免解析缺失的类型。
     * @param targetClassName 目标类全名
     * @param mixinClassName 注入类全名
     * @return 可选依赖存在或属于通用注入时为真
     */
    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (mixinClassName == null) return true;
        if (mixinClassName.contains(".compat.physicsmod.")) return physicsModLoaded;
        if (mixinClassName.contains(".compat.yuushya.")) return yuushyaLoaded;
        if (mixinClassName.startsWith(VS2_COMPAT_PREFIX)) {
            return vs2Loaded;
        }
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }
}
