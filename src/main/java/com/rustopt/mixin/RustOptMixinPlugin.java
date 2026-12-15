package com.rustopt.mixin;

import net.neoforged.fml.loading.FMLLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Conditional Mixin loader ensuring optional mod-compatibility mixins (e.g., NuclearRadiation)
 * are only loaded and applied when the target mod is present in the modpack.
 */
public final class RustOptMixinPlugin implements IMixinConfigPlugin {
    private static final String NR_COMPAT_PREFIX = "com.rustopt.mixin.compat.nr.";
    private static final String AE2_COMPAT_PREFIX = "com.rustopt.mixin.compat.ae2.";
    private boolean nuclearRadiationPresent;
    private boolean ae2Present;

    @Override
    public void onLoad(String mixinPackage) {
        this.nuclearRadiationPresent =
                FMLLoader.getLoadingModList().getModFileById("nuclear_radiation") != null;
        this.ae2Present =
                FMLLoader.getLoadingModList().getModFileById("ae2") != null;
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (mixinClassName.startsWith(NR_COMPAT_PREFIX)) {
            return nuclearRadiationPresent;
        }
        if (mixinClassName.startsWith(AE2_COMPAT_PREFIX)) {
            return ae2Present;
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
