package me.suschunks.mixin;

import com.mojang.math.Transformation;
import net.minecraft.util.Brightness;
import net.minecraft.world.entity.Display;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(Display.class)
public interface DisplayInvoker {
    @Invoker("setTransformation")
    void suschunks$setTransformation(Transformation transformation);

    @Invoker("setViewRange")
    void suschunks$setViewRange(float range);

    @Invoker("setBrightnessOverride")
    void suschunks$setBrightness(Brightness brightness);

    @Invoker("setBillboardConstraints")
    void suschunks$setBillboard(Display.BillboardConstraints constraints);
}
