package neoggtu.resolutionscaler.render;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.joml.Vector4f;

/**
 * REAL MOTION VECTORS FOR ENTITIES -- the largest structural gap this upscaler
 * had, and the one neither competing Minecraft upscaler has closed.
 *
 * <p>========================== WHAT WAS WRONG ============================
 *
 * <p>{@code accumulate.fsh} has no motion vectors from the game, so it
 * RECONSTRUCTS them: unproject the pixel's depth, move it by the camera
 * translation, project it through the previous camera. That is exact for
 * anything nailed to the world, and simply false for anything that moves on
 * its own -- mobs, players, dropped items, arrows, boats, minecarts. Those
 * pixels fetch history from where the world behind them was, so the history is
 * a picture of the background, and the accumulator either smears it into a
 * trail or throws it away by reactive rejection. Both cost: the first is
 * ghosting, the second is the entity losing super-resolution entirely.
 *
 * <p>THE MINECRAFT-SPECIFIC INSIGHT IS THAT THE GAME GIVES THE ANSWER AWAY.
 * Every entity carries its previous tick position ({@code xOld/yOld/zOld}), and
 * this class keeps its own previous-FRAME position besides, so the screen-space
 * motion of any entity is two projections and a subtraction on the CPU. FSR and
 * DLSS have to be handed this by the engine; here it is free.
 *
 * <p>========================= HOW IT IS DRAWN ============================
 *
 * <p>The result is splatted into a low-res RGBA8 target as one screen-space
 * quad per entity, {@code RG} = 16-bit x, {@code BA} = 16-bit y.
 *
 * <p>NO VERTEX BUFFER AND NO NEW VERTEX FORMAT. The quads are built inside the
 * vertex shader from {@code gl_VertexID} against a uniform array, exactly the
 * trick every pass here already uses to draw its fullscreen triangle with
 * {@code DefaultVertexFormat.EMPTY}. Standing up a dynamic VBO and a second
 * vertex format in blaze3d's pipeline API would have been the bulk of the work
 * and buys nothing.
 *
 * <p>NO DEPTH ATTACHMENT EITHER. Where two entities overlap the nearer one has
 * to win, which is what FSR3 spends atomics on; here the quads are simply
 * SORTED FAR TO NEAR on the CPU and drawn in that order, so the nearest writes
 * last. Painter's algorithm is exact for opaque quads, costs a sort of at most
 * a couple of hundred elements, and needs no API this GL 3.3 target might not
 * have.
 *
 * <p>========================= WHAT IS NOT SPLATTED =======================
 *
 * <p>Entities whose screen motion is below {@link #MIN_MV_UV} are skipped
 * outright. A standing mob, an item frame or an armour stand is world geometry
 * as far as reprojection is concerned, and the camera-reconstructed vector is
 * already exactly right for it -- writing an entity vector there could only
 * replace a correct number with an approximate one. This also keeps the quad
 * count near zero in an ordinary scene, so the pass costs nothing when it has
 * nothing to say.
 *
 * <p>Entities moving faster than {@link #MV_RANGE} are skipped too: past that
 * the encoding saturates, and a motion vector that long cannot produce usable
 * history anyway.
 *
 * <p>KNOWN APPROXIMATION, WRITTEN DOWN RATHER THAN HIDDEN: one vector per
 * entity, taken at its bounding-box centre, covering the whole screen-space
 * box. Two things follow. Rotation and limb animation inside the box are not
 * represented, and the box is fatter than the silhouette, so the vector leaks
 * onto background pixels around the entity. The consumer in accumulate.fsh is
 * built expecting both -- it treats this as a CANDIDATE and keeps the camera
 * vector unless the entity one actually explains the pixel better.
 */
public final class EntityVelocity {
   /**
    * Quad budget. Each entity costs two vec4 of uniform storage, so this is
    * 6160 bytes of a block GL 3.3 guarantees can hold 16384 -- and the nearest
    * few dozen entities are the only ones whose ghosting is visible anyway.
    */
   private static final int MAX_ENTITIES = 192;
   private static final int ENTITY_INFO_BYTES = 16 + MAX_ENTITIES * 32;
   /**
    * Half-range of the encoded motion vector, in UV per frame. THE SHADER SIDE
    * READS THIS OUT OF THE UNIFORM BLOCK rather than repeating the constant, so
    * there is one source of truth for it.
    *
    * <p>0.25 of the screen in a single frame is already far past the point
    * where any temporal method has usable history; the range is spent on
    * resolution instead. 16 bits over +/-0.25 is 7.6e-6 of screen width, i.e.
    * about 1/50 of an output pixel at 1440p -- two orders below the reprojection
    * accuracy that matters.
    */
   public static final float MV_RANGE = 0.25F;
   /**
    * Below this the entity is treated as world geometry. A fifth of a low-res
    * texel at a 0.67 render scale on 1440p is roughly 0.0001 in UV; the camera
    * reconstruction is exact for anything this slow.
    */
   private static final float MIN_MV_UV = 1.0e-4F;


   private static Tex texture;
   private static TexView view;
   private static UboRing infoBuffer;
   private static int width = -1;
   private static int height = -1;
   /**
    * Bounding-box centre, in world space, as of the PREVIOUS frame, by entity id.
    *
    * <p>=====================================================================
    * NOTHING IN HERE IS ALLOCATED PER ENTITY PER FRAME -- 2026-09-23
    * =====================================================================
    *
    * <p>This used to be a {@code HashMap<Integer, double[]>} and a fresh
    * {@code double[3]}, a fresh AABB, a boxed id and a map node for every
    * entity on every frame, plus a {@link Splat} for each moving one. Entity
    * ids are past the boxing cache almost at once, so a busy farm at 80 real fps
    * was hundreds of thousands of short-lived objects a second, and the garbage
    * collector charges for those in pauses, i.e. in exactly the frame-time
    * spikes frame generation is trying to hide. Now: primitive-keyed maps, the
    * centre arrays recycled through {@link #spareCentres}, splats pooled, the
    * matrices and the scratch vector static, and the box corners computed as
    * plain doubles instead of through {@code AABB#move}.
    */
   private static Int2ObjectOpenHashMap<double[]> prevCentres = new Int2ObjectOpenHashMap<>();
   private static Int2ObjectOpenHashMap<double[]> nextCentres = new Int2ObjectOpenHashMap<>();
   /** Centre arrays handed back by the map that just stopped being "previous". */
   private static final ArrayDeque<double[]> spareCentres = new ArrayDeque<>();
   /** Every Splat ever made; the first {@link #splatsUsed} are this frame's. */
   private static final ArrayList<Splat> splatPool = new ArrayList<>();
   private static int splatsUsed;
   /** This frame's splats, in pool order until sorted. Reused, never reallocated. */
   private static final ArrayList<Splat> splats = new ArrayList<>();
   private static final Comparator<Splat> NEAR_TO_FAR = (a, b) -> Double.compare(a.distance, b.distance);
   private static final Matrix4f vpCurr = new Matrix4f();
   private static final Matrix4f vpPrev = new Matrix4f();
   private static final Vector4f scratch = new Vector4f();

   private EntityVelocity() {
   }

   /** One entity's contribution: where it is on screen, where it came from, how far away. */
   private static final class Splat {
      float minX;
      float minY;
      float maxX;
      float maxY;
      float mvX;
      float mvY;
      double distance;
   }

   /**
    * Builds this frame's entity velocity field.
    *
    * @return the low-res velocity target, or {@code null} when there is nothing
    *         moving worth splatting -- in which case the accumulator is told to
    *         skip the whole mechanism rather than sample an empty texture.
    */
   public static TexView capture(
      int lowWidth,
      int lowHeight,
      Matrix4f projCurr,
      Matrix4f viewCurr,
      Matrix4f projPrev,
      Matrix4f viewPrev,
      double camX,
      double camY,
      double camZ,
      double camPrevX,
      double camPrevY,
      double camPrevZ,
      float partialTick,
      boolean hasPrev
   ) {
      Minecraft mc = Minecraft.getInstance();
      ClientLevel level = mc.level;
      if (level == null) {
         // Also drop the position history: the next level loaded would
         // otherwise have its entity ids matched against positions from the
         // previous world, and produce motion vectors out of the difference
         // between two unrelated places.
         reset();
         release();
         return null;
      }

      vpCurr.set(projCurr).mul(viewCurr);
      vpPrev.set(projPrev).mul(viewPrev);

      splats.clear();
      splatsUsed = 0;
      recycle(nextCentres);

      for (Entity entity : level.entitiesForRendering()) {
         // THE BOUNDING BOX IS AT THE TICK POSITION, THE ENTITY IS DRAWN AT THE
         // INTERPOLATED ONE. Ticks are 50 ms apart and frames can be 8, so at a
         // high frame rate the box trails what is actually on screen by up to
         // six frames of motion -- which for a fast entity is larger than the
         // motion vector being measured. Shift the box by the same interpolation
         // the renderer applies. Done on the six bounds directly rather than
         // through AABB#move, which would allocate a box per entity per frame.
         AABB bb = entity.getBoundingBox();
         double shiftX = (entity.xOld + (entity.getX() - entity.xOld) * partialTick) - entity.getX();
         double shiftY = (entity.yOld + (entity.getY() - entity.yOld) * partialTick) - entity.getY();
         double shiftZ = (entity.zOld + (entity.getZ() - entity.zOld) * partialTick) - entity.getZ();
         double minX = bb.minX + shiftX;
         double minY = bb.minY + shiftY;
         double minZ = bb.minZ + shiftZ;
         double maxX = bb.maxX + shiftX;
         double maxY = bb.maxY + shiftY;
         double maxZ = bb.maxZ + shiftZ;
         double cx = (minX + maxX) * 0.5;
         double cy = (minY + maxY) * 0.5;
         double cz = (minZ + maxZ) * 0.5;
         int id = entity.getId();
         double[] centre = spareCentres.isEmpty() ? new double[3] : spareCentres.pop();
         centre[0] = cx;
         centre[1] = cy;
         centre[2] = cz;
         double[] previous = prevCentres.get(id);
         nextCentres.put(id, centre);

         // No record from last frame means the entity just came into view (or
         // this is the first frame). There is no motion to state, and guessing
         // one from the tick positions would be a different quantity.
         if (!hasPrev || previous == null || splats.size() >= MAX_ENTITIES * 2) {
            continue;
         }

         // Where the entity's centre is NOW, through this frame's camera, and
         // where it was LAST frame, through last frame's camera. Both are
         // camera-relative because that is how Minecraft renders and how
         // accumulate.fsh's own reprojection is set up -- the camera
         // translation must not be baked into either matrix.
         float uNow = project(vpCurr, scratch, cx - camX, cy - camY, cz - camZ);
         if (Float.isNaN(uNow)) {
            continue;
         }

         float vNow = scratch.y;
         float uPrev = project(vpPrev, scratch, previous[0] - camPrevX, previous[1] - camPrevY, previous[2] - camPrevZ);
         if (Float.isNaN(uPrev)) {
            continue;
         }

         float vPrev = scratch.y;
         // THE SAME CONVENTION accumulate.fsh uses: mv is the difference of two
         // UNJITTERED uv positions, and the shader reads history at uv - mv.
         // Both matrices here are the unjittered ones the hook records.
         float mvX = uNow - uPrev;
         float mvY = vNow - vPrev;
         if (Math.abs(mvX) < MIN_MV_UV && Math.abs(mvY) < MIN_MV_UV) {
            continue;
         }

         if (Math.abs(mvX) >= MV_RANGE || Math.abs(mvY) >= MV_RANGE) {
            continue;
         }

         Splat splat = projectBox(vpCurr, scratch, minX, minY, minZ, maxX, maxY, maxZ, camX, camY, camZ);
         if (splat == null) {
            continue;
         }

         splat.mvX = mvX;
         splat.mvY = mvY;
         double dx = cx - camX;
         double dy = cy - camY;
         double dz = cz - camZ;
         splat.distance = dx * dx + dy * dy + dz * dz;
         splats.add(splat);
      }

      Int2ObjectOpenHashMap<double[]> swap = prevCentres;
      prevCentres = nextCentres;
      nextCentres = swap;

      // Nothing moving. Return null so the accumulator skips the mechanism
      // entirely -- but DO NOT free the target. Entities start and stop moving
      // constantly, and freeing here would mean a GPU texture destroyed and
      // recreated every time a mob pauses, which is both slower than the pass
      // it is avoiding and a steady source of allocator churn. The target is
      // one low-res RGBA8; it is released when the feature or the upscaler is
      // switched off, which is when it is genuinely dead.
      if (splats.isEmpty()) {
         return null;
      }

      // Nearest entities are the ones whose ghosting is visible, so they are the
      // ones that survive the budget -- but they have to be DRAWN last, because
      // without a depth buffer the last write wins. Sort near to far, cut, then
      // walk backwards when filling the buffer.
      splats.sort(NEAR_TO_FAR);
      int count = Math.min(splats.size(), MAX_ENTITIES);

      ensure(lowWidth, lowHeight);
      ensureBuffer();
      Encoder encoder = GpuCompat.encoder();
      try (MappedBuffer mapped = GpuCompat.map(encoder, infoBuffer.next())) {
         Std140 builder = GpuCompat.std140(mapped.data());
         builder.putVec4(count, MV_RANGE, 0.0F, 0.0F);
         for (int i = count - 1; i >= 0; i--) {
            Splat splat = splats.get(i);
            builder.putVec4(splat.minX, splat.minY, splat.maxX, splat.maxY);
            builder.putVec4(splat.mvX, splat.mvY, 0.0F, 0.0F);
         }
      }

      // Cleared to zero, and the fragment shader is forbidden from producing an
      // all-zero texel, so "every channel is zero" is an unambiguous "no entity
      // here". That is what saves a fifth channel the format does not have.
      GpuTimer.begin(GpuTimer.SPAN_ENTITY_VEL);

      try (Pass pass = GpuCompat.passClearedToZero(encoder, () -> "ResolutionScaler entity velocity", view)) {
         pass.setPipeline(ResolutionScalerPipelines.ENTITY_VEL);
         pass.setUniform("EntityInfo", infoBuffer.current());
         GpuCompat.draw(pass, count * 6);
      }

      GpuTimer.end(GpuTimer.SPAN_ENTITY_VEL);
      return view;
   }

   /**
    * Empties a centre map, keeping its arrays for the next frame. The map's own
    * table is kept too -- {@code clear()} does not shrink it -- so a steady
    * entity count stops allocating anything after the first few frames.
    */
   private static void recycle(Int2ObjectOpenHashMap<double[]> map) {
      for (double[] centre : map.values()) {
         spareCentres.push(centre);
      }

      map.clear();
   }

   /** The next pooled splat, growing the pool only when a frame needs more than any before it. */
   private static Splat nextSplat() {
      if (splatsUsed == splatPool.size()) {
         splatPool.add(new Splat());
      }

      return splatPool.get(splatsUsed++);
   }

   /**
    * Projects one point and returns its u, leaving the full projected position
    * in {@code out} so the caller can read v without a second call. Returns NaN
    * when the point is behind the camera, where the perspective divide is
    * meaningless.
    */
   private static float project(Matrix4f vp, Vector4f out, double x, double y, double z) {
      out.set((float)x, (float)y, (float)z, 1.0F);
      vp.transform(out);
      if (out.w <= 1.0e-6F) {
         return Float.NaN;
      }

      float inv = 1.0F / out.w;
      float u = out.x * inv * 0.5F + 0.5F;
      float v = out.y * inv * 0.5F + 0.5F;
      out.y = v;
      return u;
   }

   /**
    * Screen-space bound of the world-space box, in NDC, or {@code null} when
    * the box crosses the camera plane or lands entirely off screen.
    *
    * <p>ALL EIGHT CORNERS MUST BE IN FRONT OF THE CAMERA. A box straddling the
    * near plane has corners with w of both signs, and the perspective divide
    * then flings them to opposite edges of the screen -- the bound would come
    * out as the whole viewport, and the entity's motion vector would be
    * splatted over everything. Dropping those entities is correct: they are
    * touching the camera, where there is no usable history regardless.
    */
   private static Splat projectBox(
      Matrix4f vp,
      Vector4f scratch,
      double boxMinX,
      double boxMinY,
      double boxMinZ,
      double boxMaxX,
      double boxMaxY,
      double boxMaxZ,
      double camX,
      double camY,
      double camZ
   ) {
      float minX = Float.MAX_VALUE;
      float minY = Float.MAX_VALUE;
      float maxX = -Float.MAX_VALUE;
      float maxY = -Float.MAX_VALUE;
      for (int corner = 0; corner < 8; corner++) {
         double x = ((corner & 1) == 0 ? boxMinX : boxMaxX) - camX;
         double y = ((corner & 2) == 0 ? boxMinY : boxMaxY) - camY;
         double z = ((corner & 4) == 0 ? boxMinZ : boxMaxZ) - camZ;
         scratch.set((float)x, (float)y, (float)z, 1.0F);
         vp.transform(scratch);
         if (scratch.w <= 1.0e-6F) {
            return null;
         }

         float inv = 1.0F / scratch.w;
         float ndcX = scratch.x * inv;
         float ndcY = scratch.y * inv;
         minX = Math.min(minX, ndcX);
         minY = Math.min(minY, ndcY);
         maxX = Math.max(maxX, ndcX);
         maxY = Math.max(maxY, ndcY);
      }

      if (maxX < -1.0F || minX > 1.0F || maxY < -1.0F || minY > 1.0F) {
         return null;
      }

      Splat splat = nextSplat();
      splat.minX = Math.max(minX, -1.0F);
      splat.minY = Math.max(minY, -1.0F);
      splat.maxX = Math.min(maxX, 1.0F);
      splat.maxY = Math.min(maxY, 1.0F);
      return splat;
   }

   public static void release() {
      if (texture != null) {
         view.close();
         texture.close();
         texture = null;
         view = null;
         width = -1;
         height = -1;
      }
   }

   /** Drops the position history, so nothing claims motion across a teleport or a world change. */
   public static void reset() {
      prevCentres.clear();
      nextCentres.clear();
   }

   private static void ensure(int w, int h) {
      if (texture != null && width == w && height == h) {
         return;
      }

      if (texture != null) {
         view.close();
         texture.close();
      }

      texture = GpuCompat.createTexture(() -> "resolutionscaler_entity_vel", TexFmt.RGBA8, w, h);
      view = GpuCompat.view(texture);
      width = w;
      height = h;
   }

   private static void ensureBuffer() {
      if (infoBuffer == null) {
         infoBuffer = new UboRing(() -> "resolutionscaler_entity_info", ENTITY_INFO_BYTES);
      }
   }
}
