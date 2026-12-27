package fuyi.modid.ancient.asm.accessors;

import com.mojang.datafixers.util.Either;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.levelgen.structure.pools.SinglePoolElement;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 拿 SinglePoolElement 的模板 location（Identifier 或模板实例），用于枚举结构内箱子。 */
@Mixin(SinglePoolElement.class)
public interface ISinglePoolElement {
    @Accessor("template")
    Either<Identifier, StructureTemplate> getLocation();
}
