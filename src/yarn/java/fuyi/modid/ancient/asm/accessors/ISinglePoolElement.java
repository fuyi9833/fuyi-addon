package fuyi.modid.ancient.asm.accessors;

import com.mojang.datafixers.util.Either;
import net.minecraft.structure.StructureTemplate;
import net.minecraft.structure.pool.SinglePoolElement;
import net.minecraft.util.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 拿 SinglePoolElement 的模板 location（Identifier 或模板实例），用于枚举结构内箱子。 */
@Mixin(SinglePoolElement.class)
public interface ISinglePoolElement {
    @Accessor("location")
    Either<Identifier, StructureTemplate> getLocation();
}
