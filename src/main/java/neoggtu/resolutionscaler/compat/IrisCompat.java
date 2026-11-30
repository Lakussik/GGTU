package neoggtu.resolutionscaler.compat;

import java.nio.file.Path;

public final class IrisCompat {
   private static final boolean IRIS_LOADED = VersionCompat.isShaderModLoaded();

   private IrisCompat() {
   }

   public static boolean isIrisLoaded() {
      return IRIS_LOADED;
   }

   public static boolean isShaderPackInUse() {
      return !IRIS_LOADED ? false : IrisWrapper.isShaderPackInUse();
   }

   public static String getCurrentShaderPackName() {
      return IRIS_LOADED && IrisWrapper.isShaderPackInUse() ? IrisWrapper.getCurrentPackName() : null;
   }

   public static Path getShaderpacksDirectory() {
      return !IRIS_LOADED ? null : IrisWrapper.getShaderpacksDirectory();
   }

   public static void reloadShaderpack() {
      if (IRIS_LOADED) {
         IrisWrapper.reload();
      }
   }

   /**
    * True while Iris is rendering into its shadow map. Free when Iris is absent
    * -- IRIS_LOADED is a static final boolean, so the whole call folds away.
    * See FramePresenter for why the mid-frame present must stay out of that
    * window.
    */
   public static boolean areShadowsBeingRendered() {
      return IRIS_LOADED && IrisWrapper.areShadowsBeingRendered();
   }
}
