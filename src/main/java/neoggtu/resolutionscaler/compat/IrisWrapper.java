package neoggtu.resolutionscaler.compat;

import neoggtu.resolutionscaler.ResolutionScaler;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.nio.file.Path;

final class IrisWrapper {
   private static boolean initialized;
   private static boolean available;
   private static Object irisApiInstance;
   private static Method isShaderPackInUseMethod;
   private static boolean packInfoAvailable;
   private static Method getCurrentPackNameMethod;
   private static Method getShaderpacksDirectoryMethod;
   private static Method reloadMethod;

   private IrisWrapper() {
   }

   private static synchronized void init() {
      if (!initialized) {
         initialized = true;

         try {
            Class<?> irisApi = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
            irisApiInstance = irisApi.getMethod("getInstance").invoke(null);
            isShaderPackInUseMethod = irisApi.getMethod("isShaderPackInUse");
            available = irisApiInstance != null;
         } catch (Throwable t) {
            ResolutionScaler.LOGGER.warn("Iris обнаружен, но IrisApi v0 недоступен — интеграция отключена", t);
            available = false;
         }

         try {
            Class<?> iris = Class.forName("net.irisshaders.iris.Iris");
            getCurrentPackNameMethod = iris.getMethod("getCurrentPackName");
            getShaderpacksDirectoryMethod = iris.getMethod("getShaderpacksDirectory");
            reloadMethod = iris.getMethod("reload");
            packInfoAvailable = true;
         } catch (Throwable t) {
            ResolutionScaler.LOGGER.warn("Iris обнаружен, но внутренние методы работы с шейдерпаками недоступны — синхронизация пресетов отключена", t);
            packInfoAvailable = false;
         }
      }
   }

   static boolean isShaderPackInUse() {
      init();
      if (!available) {
         return false;
      }

      try {
         return (Boolean)isShaderPackInUseMethod.invoke(irisApiInstance);
      } catch (Throwable t) {
         ResolutionScaler.LOGGER.warn("Не удалось вызвать IrisApi#isShaderPackInUse", t);
         return false;
      }
   }

   static String getCurrentPackName() {
      init();
      if (!packInfoAvailable) {
         return null;
      }

      try {
         return (String)getCurrentPackNameMethod.invoke(null);
      } catch (Throwable t) {
         ResolutionScaler.LOGGER.warn("Не удалось вызвать Iris#getCurrentPackName", t);
         return null;
      }
   }

   static Path getShaderpacksDirectory() {
      init();
      if (!packInfoAvailable) {
         return null;
      }

      try {
         return (Path)getShaderpacksDirectoryMethod.invoke(null);
      } catch (Throwable t) {
         ResolutionScaler.LOGGER.warn("Не удалось вызвать Iris#getShaderpacksDirectory", t);
         return null;
      }
   }

   static void reload() {
      init();
      if (packInfoAvailable) {
         try {
            reloadMethod.invoke(null);
         } catch (Throwable t) {
            ResolutionScaler.LOGGER.warn("Не удалось перезагрузить шейдерпак (Iris#reload)", t);
         }
      }
   }

   /**
    * Whether Iris is filling its shadow map RIGHT NOW.
    *
    * <p>Unlike everything else here this is asked from inside the render loop --
    * once per render pass boundary while a mid-frame present is waiting -- so it
    * deliberately avoids {@link #init()}: that method is synchronized, and taking
    * a monitor dozens of times a frame to read a flag is a cost with no purpose.
    * A holder class gives the same lazy, thread-safe lookup for free, and after
    * the first use the call is a null check plus an invokeExact.
    */
   static boolean areShadowsBeingRendered() {
      MethodHandle handle = ShadowState.HANDLE;
      if (handle == null) {
         return false;
      }

      try {
         return (boolean)handle.invokeExact();
      } catch (Throwable t) {
         ResolutionScaler.LOGGER.warn("Не удалось спросить Iris о проходе теней — показ в середине кадра больше не будет его обходить", t);
         ShadowState.HANDLE = null;
         return false;
      }
   }

   private static final class ShadowState {
      static MethodHandle HANDLE = lookup();

      private static MethodHandle lookup() {
         try {
            Class<?> state = Class.forName("net.irisshaders.iris.shadows.ShadowRenderingState");
            return MethodHandles.publicLookup().findStatic(state, "areShadowsCurrentlyBeingRendered", MethodType.methodType(boolean.class));
         } catch (Throwable t) {
            ResolutionScaler.LOGGER
               .warn(
                  "Iris обнаружен, но ShadowRenderingState#areShadowsCurrentlyBeingRendered недоступен — показ в середине кадра не сможет обойти проход теней",
                  t
               );
            return null;
         }
      }
   }
}
