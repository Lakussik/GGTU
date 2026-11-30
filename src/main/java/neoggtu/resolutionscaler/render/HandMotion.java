package neoggtu.resolutionscaler.render;

import neoggtu.resolutionscaler.ResolutionScalerConfig;
import org.joml.Matrix4f;
import org.joml.Vector4f;

/**
 * How the first-person hand moved between the last two real frames -- so the
 * synthetic frames can move it too.
 *
 * <p>=====================================================================
 * WHY THE HAND JUDDERED WHILE EVERYTHING ELSE WAS SMOOTH -- 2026-09-26
 * =====================================================================
 *
 * <p>framegen.fsh took the hand (and the HUD) straight from the real frame in
 * every synthetic one: the hand has no motion vectors of its own -- it is not in
 * the world, it is drawn in camera space -- and warping it with the world's
 * vectors was the halo of 2026-08-30. So at x4 and 30 real frames the world
 * moved 120 times a second and the hand 30, and next to a smooth world a hand
 * bobbing in 30 steps reads as judder.
 *
 * <p>The hand's motion does not need estimating, though: Minecraft computes it.
 * Walking bob, the hurt shake and the lag of the arm behind the camera when the
 * view turns are all applied to one PoseStack before either arm is drawn, and
 * that pose is captured here from the per-version {@code HandPoseMixin}, at the
 * head of "draw one arm with its item". A point of the hand at view position
 * {@code v} in frame N was at {@code B(N-1) * inverse(B(N)) * v} in frame N-1;
 * framegen.fsh projects that at the hand's typical distance and moves the hand
 * by {@code (1 - phase)} of it.
 *
 * <p>WHAT IT DOES NOT COVER, on purpose: what each arm adds after that point --
 * the attack swing, the equip animation. Those are per arm and per version, and
 * a swing is a fast motion that reads as a swing at any rate. The base pose is
 * the continuous part, and the continuous part is what judders.
 */
public final class HandMotion {
   /**
    * The hand's projection: vanilla and Iris both draw it with a fixed 70
    * degree vertical field of view, whatever the player's FOV setting.
    */
   public static final float TAN_HALF_FOV = (float)Math.tan(Math.toRadians(35.0));
   /** Where the hand model sits in front of the eye; the shader unprojects every hand pixel onto this plane. */
   public static final float HAND_DISTANCE = 0.75F;
   /** Farther than this between two real frames is a cut, not a motion: equip, respawn, a camera switch. */
   private static final float MAX_SHIFT_NDC = 0.4F;

   private static final Matrix4f current = new Matrix4f();
   private static final Matrix4f previous = new Matrix4f();
   private static final Matrix4f delta = new Matrix4f();
   private static final Vector4f probe = new Vector4f();
   private static boolean capturedThisFrame;
   /** Whether {@link #previous} holds the pose of the frame just before this one. */
   private static boolean havePrevious;

   private HandMotion() {
   }

   /**
    * The pose both arms are drawn from, this frame. Only the first call of a
    * frame counts: Iris draws the hand twice (solid, then translucent) with the
    * same pose, and the off hand shares it too.
    */
   public static void capture(Matrix4f pose) {
      if (!capturedThisFrame) {
         current.set(pose);
         capturedThisFrame = true;
      }
   }

   /**
    * The same, where the version draws the hand under a model-view that is not
    * the identity: {@code modelView * pose} is what its vertices are moved by.
    * 1.21.11 and later start the hand's stack from the inverse camera rotation
    * and put the rotation back in the model-view; the stack alone would make
    * every turn of the view look like a motion of the hand.
    */
   public static void capture(org.joml.Matrix4fc modelView, Matrix4f pose) {
      if (!capturedThisFrame) {
         modelView.mul(pose, current);
         capturedThisFrame = true;
      }
   }

   /**
    * The end of a frame: this frame's pose becomes the previous one. A frame
    * that drew no hand (F1, third person, a screen over the world) leaves
    * nothing to interpolate from on either side of it.
    */
   public static void endFrame() {
      if (capturedThisFrame) {
         previous.set(current);
      }

      havePrevious = capturedThisFrame;
      capturedThisFrame = false;
   }

   /**
    * {@code B(N-1) * inverse(B(N))} into {@code out}, for the frame being
    * generated -- or false, with nothing written, when there is no pair of
    * poses to take it from or the motion is a cut.
    */
   public static boolean delta(Matrix4f out, float aspect) {
      if (!ResolutionScalerConfig.get().isFrameGenSmoothHand() || !capturedThisFrame || !havePrevious) {
         return false;
      }

      // endFrame has not run yet for this frame, so "current" is B(N) and
      // "previous" still B(N-1).
      current.invert(delta);
      previous.mul(delta, delta);
      if (!Float.isFinite(delta.m00()) || shiftAtCentre(aspect) > MAX_SHIFT_NDC) {
         return false;
      }

      out.set(delta);
      return true;
   }

   /** How far the hand point straight ahead of the eye moves, in NDC -- the sanity check for a cut. */
   private static float shiftAtCentre(float aspect) {
      probe.set(0.0F, 0.0F, -HAND_DISTANCE, 1.0F);
      delta.transform(probe);
      float w = Math.max(-probe.z, 1.0e-3F);
      float x = probe.x / (w * TAN_HALF_FOV * aspect);
      float y = probe.y / (w * TAN_HALF_FOV);
      return (float)Math.sqrt(x * x + y * y);
   }
}
