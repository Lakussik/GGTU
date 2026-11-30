package neoggtu.resolutionscaler.compat;

import neoggtu.resolutionscaler.ResolutionScaler;
import com.mojang.blaze3d.pipeline.RenderTarget;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;

public final class IrisDepthVersionFix {
   private static boolean resolved;
   private static boolean available;
   private static Field versionField;
   private static int counter = 1073741824;
   private static WeakReference<RenderTarget> stampedTarget;
   private static int stampedValue;

   private IrisDepthVersionFix() {
   }

   public static void bump(RenderTarget target) {
      if (target != null && IrisCompat.isIrisLoaded()) {
         if (!resolved) {
            resolve();
         }

         if (available) {
            try {
               if (stampedTarget != null && stampedTarget.get() == target && versionField.getInt(target) == stampedValue) {
                  return;
               }

               stampedValue = ++counter;
               versionField.setInt(target, stampedValue);
               stampedTarget = new WeakReference<>(target);
            } catch (Throwable t) {
               available = false;
               ResolutionScaler.LOGGER
                  .warn("IrisDepthVersionFix: не удалось обновить iris$depthBufferVersion — окклюзия облаков/тумана под шейдерами может быть сломана", t);
            }
         }
      }
   }

   private static void resolve() {
      resolved = true;

      try {
         Field f = RenderTarget.class.getDeclaredField("iris$depthBufferVersion");
         f.setAccessible(true);
         versionField = f;
         available = true;
         ResolutionScaler.LOGGER.info("IrisDepthVersionFix: активен — правлю кэш глубины Iris при подмене render target");
      } catch (Throwable t) {
         available = false;
         ResolutionScaler.LOGGER
            .info(
               "IrisDepthVersionFix: поле iris$depthBufferVersion не найдено — фикс не активен (другая версия Iris?); окклюзия облаков под шейдерами может быть нарушена"
            );
      }
   }
}
