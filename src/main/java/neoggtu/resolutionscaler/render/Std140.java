package neoggtu.resolutionscaler.render;

import org.joml.Matrix4fc;

/**
 * Writes the std140 layout into a mapped uniform buffer.
 *
 * <p>=====================================================================
 * WHY THIS IS OURS AND NOT MINECRAFT'S
 * =====================================================================
 *
 * <p>The Fabric versions ship {@code com.mojang.blaze3d.buffers.Std140Builder},
 * and this mod used it directly at ten call sites. Minecraft 1.20.1 has nothing
 * of the kind -- its shader system has no uniform blocks at all, which is
 * precisely why the 1.20.1 GPU layer is written against raw GL 3.3 rather than
 * against {@code ShaderInstance}.
 *
 * <p>std140 itself is not a Minecraft thing, though; it is a paragraph of the GL
 * specification, and the three shapes this mod writes are the easy ones -- vec2
 * and vec4 are 8 and 16 bytes at their own alignment, mat4 is four vec4s. So the
 * 1.20.1 copy implements it outright instead of borrowing it.
 *
 * <p>THE ORDER OF THE CALLS IS THE LAYOUT. Nothing here checks that what is
 * written matches what the shader declares -- the compiler cannot, and neither
 * can the driver. That check is done by hand against {@code ACCUM_INFO_BYTES} and
 * its siblings, and the note in {@code accumulate.fsh} about a retired field
 * KEEPING ITS SLOT is what that costs when it is forgotten.
 */
public interface Std140 {
   /** Two floats at 8-byte alignment. */
   Std140 putVec2(float x, float y);

   /** Four floats at 16-byte alignment. */
   Std140 putVec4(float x, float y, float z, float w);

   /** Sixteen floats, column-major, at 16-byte alignment. */
   Std140 putMat4f(Matrix4fc matrix);
}
