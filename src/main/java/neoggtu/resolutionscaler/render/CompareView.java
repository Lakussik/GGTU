package neoggtu.resolutionscaler.render;

/**
 * THE BEFORE/AFTER SPLIT -- 2026-10-01, Alt+U.
 *
 * <p>The left half of the screen shows the frame the upscaler was GIVEN, just
 * stretched to the display with the hardware bilinear filter; the right half is
 * what the mod made of it; a thin line marks the split. It answers "what is this
 * mod actually doing for me" with a picture instead of a settings page, and it is
 * the screenshot for the mod page.
 *
 * <p>DRAWN IN THE LAST PASS, mcas.fsh, rather than as a pass of its own: that pass
 * already reads every output pixel and already applies the colour grade, so the
 * left half is graded exactly like the right one and the comparison is about the
 * upscale and nothing else. It is NOT sharpened -- sharpening belongs to the
 * mod's side of the line.
 *
 * <p>THE JITTER IS TAKEN BACK OUT of the left half (the sample point is moved by
 * the same sub-pixel offset the projection was moved by, exactly as measu.fsh
 * does), or the "before" side would swim by half a low-res pixel every frame and
 * look worse than lowering the resolution really looks.
 *
 * <p>Session only, like the other diagnostics: nobody should start the game with
 * half the screen deliberately blurred because they forgot to switch it off.
 */
public final class CompareView {
   private static boolean enabled;
   private static TexView source;
   private static int sourceWidth;
   private static int sourceHeight;
   private static float jitterPixX;
   private static float jitterPixY;
   /** For the HUD label; written once per upscaled frame. */
   private static int scalePercent = 100;

   private CompareView() {
   }

   /** @return the new state. */
   public static boolean toggle() {
      enabled = !enabled;
      return enabled;
   }

   public static boolean isEnabled() {
      return enabled;
   }

   /**
    * The low-res frame for this frame's last pass, or nothing when the split is
    * off. Paired with {@link #clear} around the upscale, so the in-place grade
    * path (upscaler off) can never pick up a stale view.
    */
   static void offer(TexView view, int width, int height, int outWidth, float jitterX, float jitterY) {
      if (!enabled || view == null || width <= 0 || height <= 0) {
         source = null;
         return;
      }

      source = view;
      sourceWidth = width;
      sourceHeight = height;
      jitterPixX = jitterX;
      jitterPixY = jitterY;
      scalePercent = outWidth > 0 ? Math.round(width * 100.0F / outWidth) : 100;
   }

   static void clear() {
      source = null;
   }

   /** The view to stretch on the left, or null when there is no split this frame. */
   static TexView source() {
      return source;
   }

   /** UV offset that undoes the projection jitter: -JitterPix / low-res size (see measu.fsh). */
   static float uvOffsetX() {
      return -jitterPixX / sourceWidth;
   }

   static float uvOffsetY() {
      return -jitterPixY / sourceHeight;
   }

   /** Render scale of the left half, for its label. */
   public static int scalePercent() {
      return scalePercent;
   }
}
