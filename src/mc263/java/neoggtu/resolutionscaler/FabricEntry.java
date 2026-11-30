package neoggtu.resolutionscaler;

import neoggtu.resolutionscaler.render.FailSafe;
import neoggtu.resolutionscaler.render.FrameGenHud;
import com.mojang.blaze3d.systems.RenderSystem;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents.ClientStarted;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents.EndTick;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.resources.Identifier;

/**
 * WHERE FABRIC STARTS THE MOD, and nothing else.
 *
 * <p>Everything this class does is register three callbacks and hand each one
 * straight to {@link ClientBoot}, which is shared and knows nothing about
 * loaders. The split exists because the ForgeGGTU line starts at a class
 * annotated {@code @Mod} and receives ticks through {@code TickEvent} -- see
 * {@code ResolutionScalerForge}, which registers the same three things and calls
 * the same three methods.
 *
 * <p>ONE COPY PER SOURCE SET, like {@code GpuCompat}, and for the same reason:
 * the three Fabric lines spell these APIs identically today, and if one of them
 * renames {@code HudElementRegistry} tomorrow, the compile error lands on that
 * version alone rather than on all of them.
 */
public final class FabricEntry implements ModInitializer, ClientModInitializer {
   @Override
   public void onInitialize() {
      ResolutionScaler.LOGGER.info("ResolutionScaler: common init");
   }

   @Override
   public void onInitializeClient() {
      ClientBoot.init();

      // ONLY ON A FIRST LAUNCH, and only after the client is up: the hardware
      // detection needs a GPU device to ask, and there is none yet here.
      if (ClientBoot.isFirstLaunch()) {
         ClientLifecycleEvents.CLIENT_STARTED.register((ClientStarted)mc -> ClientBoot.onClientStarted());
      }

      // OPENGL ONLY, AND ON 26.3 THAT IS A CHOICE THE PLAYER CAN UNMAKE. 26.3 ships
      // a Vulkan backend next to the GL one (options.txt preferredGraphicsBackend),
      // and every pass here, the samplers and the mid-frame present go through
      // raw GL. On Vulkan the first of those would throw from inside the frame;
      // tripping the fail-safe up front turns that into "the mod is off, the game
      // draws normally", with the reason in the log.
      ClientLifecycleEvents.CLIENT_STARTED.register((ClientStarted)mc -> {
         String backend;
         try {
            backend = RenderSystem.getDevice().getDeviceInfo().backendName();
         } catch (Throwable t) {
            return;
         }

         if (backend != null && !backend.toLowerCase(java.util.Locale.ROOT).contains("gl")) {
            FailSafe.trip(
               "запуск: графический бэкенд " + backend,
               new IllegalStateException("NeoGGTU работает только на OpenGL, а игра запущена на " + backend)
            );
         }
      });

      HudElementRegistry.addLast(Identifier.fromNamespaceAndPath(ResolutionScaler.MOD_ID, "framegen_hud"), new FrameGenHud());
      ClientTickEvents.END_CLIENT_TICK.register((EndTick)ClientBoot::onEndTick);
   }
}
