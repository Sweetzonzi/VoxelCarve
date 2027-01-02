package io.github.sweetzonzi.voxel_carve.mixin;

import net.neoforged.fml.loading.LoadingModList;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * VoxelCarve 可选兼容 Mixin 加载门控插件。
 * <p>
 * 仅在检测到对应可选模组（如 {@code sable}）时才启用 {@code mixin.compat.*} 下的兼容 Mixin，
 * 确保未安装可选模组时零类加载、零强制依赖。
 */
public final class VoxelCarveMixinPlugin implements IMixinConfigPlugin {

    private static final String SABLE_MIXIN_SEGMENT = ".compat.sable.";

    @Override
    public void onLoad(String mixinPackage) {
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
        if (mixinClassName.contains(".compat.physicsmod.")) return isModLoaded("physicsmod");
        if (mixinClassName.contains(".compat.yuushya.")) return isModLoaded("yuushya");
        if (mixinClassName.contains(SABLE_MIXIN_SEGMENT)) {
            return isModLoaded("sable");
        }
        return true;
    }

    private static boolean isModLoaded(String modId) {
        try {
            LoadingModList modList = LoadingModList.get();
            return modList != null && modList.getModFileById(modId) != null;
        } catch (Throwable ignored) {
            return false;
        }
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
