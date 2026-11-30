package neoggtu.resolutionscaler.render;

/**
 * The texture formats this mod uses, named ONCE and independently of Minecraft.
 *
 * <p>=====================================================================
 * WHY THIS ENUM EXISTS AT ALL
 * =====================================================================
 *
 * <p>Minecraft 26.2 deleted {@code com.mojang.blaze3d.textures.TextureFormat} and
 * replaced it with {@code com.mojang.blaze3d.GpuFormat}, whose constants are
 * spelled differently as well ({@code RGBA8} became {@code RGBA8_UNORM},
 * {@code RED8} became {@code R8_UNORM}). Ten texture creations across six files
 * named the old type directly, so the shared code could not compile on both.
 *
 * <p>Naming the format in OUR OWN words fixes that permanently: the shared code
 * says what it wants, and {@link GpuCompat} -- one copy per Minecraft version --
 * translates. A future version renaming the formats again touches three small
 * files instead of the whole GPU layer.
 *
 * <p>ONLY THE FORMATS THE MOD ACTUALLY USES ARE HERE. The hardware audit
 * established that this Minecraft offers RGBA8/RED8/RED8I/DEPTH32 and no float
 * format at all, which is why the history is eight-bit (see accumulate.fsh); but
 * an enum constant nothing creates is a claim nobody checks, so RED8I is
 * deliberately absent until something needs it.
 */
public enum TexFmt {
   /** Four eight-bit channels, unsigned normalised. Colour, history, geometry. */
   RGBA8,
   /** One eight-bit channel, unsigned normalised. Masks and the reject buffer. */
   RED8,
   /**
    * Ten bits per colour channel and two of alpha, unsigned normalised. Added
    * 2026-09-27 for the TAAU HISTORY only: the same 32 bits per pixel as RGBA8,
    * so the same bandwidth and VRAM, with a quantisation step four times finer
    * (tools/Ratchet.java bits10 has the measurement).
    *
    * <p>26.2 and 26.3 name it themselves ({@code RGB10A2_UNORM}). 1.21.11 and
    * 26.1.2 do not have it in {@code TextureFormat}, but their GlDevice
    * allocates storage with {@code glTexImage2D} -- MUTABLE, checked in the
    * bytecode of both -- so their GpuCompat re-specifies the level as
    * {@code GL_RGB10_A2}. 1.20.1 asks GL for it directly.
    *
    * <p>Two bits of alpha are too few for the error-feedback residual, which is
    * why a ten-bit history is written with the gated dither instead.
    */
   RGB10A2,
   /**
    * A depth attachment, and the only format here that is not colour. Added
    * 2026-09-22 for frame generation's depth copy: with the upscaler off
    * the frame generator's depth is Minecraft's OWN main attachment, which
    * vanilla wipes twice between the capture and the present, so the one path
    * that needs it to survive has to own a copy.
    *
    * <p>Named after the 1.21.11 spelling because that is the line that was
    * audited; 26.2 calls the same thing {@code D32_FLOAT} and 1.20.1 asks GL for
    * a plain {@code GL_DEPTH_COMPONENT}. Which is exactly why the name is ours
    * and not theirs -- see the header.
    */
   DEPTH32
}
