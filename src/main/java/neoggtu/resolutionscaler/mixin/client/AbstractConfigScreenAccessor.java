package neoggtu.resolutionscaler.mixin.client;

import me.shedaniel.clothconfig2.gui.AbstractConfigScreen;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(AbstractConfigScreen.class)
public interface AbstractConfigScreenAccessor {
   @Accessor("parent")
   Screen resolutionScaler$getParent();
}
