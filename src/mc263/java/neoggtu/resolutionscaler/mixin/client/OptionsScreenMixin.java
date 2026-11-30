package neoggtu.resolutionscaler.mixin.client;

import neoggtu.resolutionscaler.client.ResolutionScalerConfigScreen;
import neoggtu.resolutionscaler.compat.VersionCompat;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsScreen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(OptionsScreen.class)
public abstract class OptionsScreenMixin extends Screen {
   protected OptionsScreenMixin(Component component) {
      super(component);
   }

   @Inject(method = "init", at = @At("TAIL"))
   private void resolutionScaler$addButton(CallbackInfo ci) {
      AbstractWidget doneButton = null;

      for (GuiEventListener child : this.children()) {
         if (child instanceof AbstractWidget widget && widget.getMessage().equals(CommonComponents.GUI_DONE)) {
            doneButton = widget;
            break;
         }
      }

      int x = this.width - 210;
      int y = 6;
      int width = 200;
      int height = 20;
      if (doneButton != null) {
         x = doneButton.getX();
         y = doneButton.getY() - doneButton.getHeight() - 4;
         width = doneButton.getWidth();
         height = doneButton.getHeight();
      }

      Button button = Button.builder(
            Component.translatable("text.resolutionscaler.openSettings"), b -> VersionCompat.setScreen(this.minecraft, ResolutionScalerConfigScreen.create(this))
         )
         .bounds(x, y, width, height)
         .build();
      this.addRenderableWidget(button);
   }
}
