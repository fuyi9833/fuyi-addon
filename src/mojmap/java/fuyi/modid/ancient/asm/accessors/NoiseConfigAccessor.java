package fuyi.modid.ancient.asm.accessors;

import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.RandomState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 暴露 NoiseConfig 内部的 MultiNoiseSampler（biome 查询用）。
 * 用 Mixin accessor 而非反射——生产环境类名/字段名是 intermediary 映射，
 * 反射用 yarn 名会 NoSuchFieldException，accessor 由 mixin 系统自动映射。
 */
@Mixin(RandomState.class)
public interface NoiseConfigAccessor {
    @Accessor("sampler")
    Climate.Sampler getMultiNoiseSampler();
}
