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

    @Override
    public void onLoad(String mixinPackage) {
        LoadingModList modList = LoadingModList.get();
        this.vs2Loaded = modList != null && modList.getModFileById("valkyrienskies") != null;
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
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
