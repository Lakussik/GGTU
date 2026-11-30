package neoggtu.resolutionscaler.mixin.client;

import neoggtu.resolutionscaler.client.ResolutionScalerConfigScreen;
import neoggtu.resolutionscaler.compat.VersionCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(VideoSettingsScreen.class)
public abstract class VideoSettingsScreenMixin extends OptionsSubScreen {
   protected VideoSettingsScreenMixin(Screen screen, Options options, Component component) {
      super(screen, options, component);
   }

   @Inject(method = "addOptions", at = @At("HEAD"))
   private void resolutionScaler$addSettingsButton(CallbackInfo ci) {
      this.list.addHeader(Component.translatable("text.resolutionscaler.videoSettingsHeader"));
      Button button = Button.builder(
            Component.translatable("text.resolutionscaler.openSettings"), b -> VersionCompat.setScreen(Minecraft.getInstance(), ResolutionScalerConfigScreen.create(this))
         )
         .build();
      this.list.addSmall(button, null);
   }
}
