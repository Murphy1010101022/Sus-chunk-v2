package me.suschunks.mixin;

import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Display;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(Display.TextDisplay.class)
public interface TextDisplayInvoker {
    @Invoker("setText")
    void suschunks$setText(Component text);

    @Invoker("setBackgroundColor")
    void suschunks$setBackgroundColor(int argb);

    @Invoker("setFlags")
    void suschunks$setFlags(byte flags);
}
