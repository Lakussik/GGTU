package neoggtu.resolutionscaler.mixin.client;

import neoggtu.resolutionscaler.ResolutionScaler;
import neoggtu.resolutionscaler.ResolutionScalerConfig;
import neoggtu.resolutionscaler.compat.VersionCompat;
import neoggtu.resolutionscaler.client.ResolutionScalerConfigScreen;
import neoggtu.resolutionscaler.hardware.HardwareDetector;
import java.util.List;
import me.shedaniel.clothconfig2.gui.ClothConfigScreen;
import me.shedaniel.clothconfig2.gui.ClothConfigScreen.ListWidget;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClothConfigScreen.class)
public abstract class ClothConfigScreenMixin extends Screen {
   @Shadow
   public ListWidget listWidget;

   protected ClothConfigScreenMixin(Component component) {
      super(component);
   }

   @Inject(method = "init", at = @At("TAIL"))
   private void resolutionScaler$addFooterWidgets(CallbackInfo ci) {
      String title = this.getTitle().getString();
      String mainTitle = Component.translatable("text.resolutionscaler.title").getString();
      if (title.equals(mainTitle)) {
         this.resolutionScaler$addHardwareWidgets();
      }
   }

   private void resolutionScaler$addHardwareWidgets() {
      int buttonWidth = 200;
      int buttonX = this.width / 2 - buttonWidth / 2;
      int buttonY = this.height - 58;
      int reservedTop = buttonY - 14 - 6;
      if (this.listWidget != null && this.listWidget.bottom > reservedTop) {
         this.listWidget.bottom = reservedTop;
      }

      List<GuiEventListener> children = ((ScreenChildrenAccessor)this).resolutionScaler$getChildren();
      String gpuLabel = ResolutionScalerConfig.get().getCustomGpuLabel();
      if (gpuLabel != null) {
         StringWidget label = new StringWidget(
            buttonX, buttonY - 14, buttonWidth, 12, Component.translatable("text.resolutionscaler.detectedGpu", new Object[]{gpuLabel}), this.minecraft.font
         );
         this.addRenderableOnly(label);
         this.resolutionScaler$forceFirstInChildren(children, label);
      }

      Screen parentScreen = ((AbstractConfigScreenAccessor)this).resolutionScaler$getParent();
      Button redetectButton = Button.builder(Component.translatable("text.resolutionscaler.redetectHardware"), b -> {
         // Same reasoning as HardwareDetector#runOnFirstLaunch: this reaches two
         // other mods' APIs by reflection and writes a file. A button press must
         // not be able to take the client down -- worst case the screen simply
         // reopens with the settings unchanged.
         try {
            HardwareDetector.applyNow();
         } catch (Throwable t) {
            ResolutionScaler.LOGGER.warn("ResolutionScaler: повторный детект железа не удался — настройки не изменены", t);
         }

         VersionCompat.setScreen(Minecraft.getInstance(), ResolutionScalerConfigScreen.create(parentScreen));
      }).bounds(buttonX, buttonY, buttonWidth, 20).build();
      this.addRenderableOnly(redetectButton);
      this.resolutionScaler$forceFirstInChildren(children, redetectButton);
   }

   private void resolutionScaler$forceFirstInChildren(List<GuiEventListener> children, AbstractWidget widget) {
      this.addWidget(widget);
      children.remove(widget);
      children.add(0, widget);
   }
}
