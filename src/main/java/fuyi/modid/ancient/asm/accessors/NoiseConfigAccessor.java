package fuyi.modid.ancient.asm.accessors;

import net.minecraft.world.biome.source.util.MultiNoiseUtil;
import net.minecraft.world.gen.noise.NoiseConfig;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 暴露 NoiseConfig 内部的 MultiNoiseSampler（biome 查询用）。
 * 用 Mixin accessor 而非反射——生产环境类名/字段名是 intermediary 映射，
 * 反射用 yarn 名会 NoSuchFieldException，accessor 由 mixin 系统自动映射。
 */
@Mixin(NoiseConfig.class)
public interface NoiseConfigAccessor {
    @Accessor("multiNoiseSampler")
    MultiNoiseUtil.MultiNoiseSampler getMultiNoiseSampler();
}
