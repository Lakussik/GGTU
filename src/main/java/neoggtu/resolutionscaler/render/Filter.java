package neoggtu.resolutionscaler.render;

/**
 * How a sampler reads between texels. Named in OUR OWN words, like {@link TexFmt}
 * and for the same reason: {@code com.mojang.blaze3d.textures.FilterMode} exists
 * on the Fabric versions and on Minecraft 1.20.1 there is no such type at all --
 * a sampler there is a raw GL object and the filter is a {@code GL_NEAREST} /
 * {@code GL_LINEAR} constant.
 *
 * <p>ONLY THE TWO THE MOD ACTUALLY ASKS FOR. Mipmapped filters are deliberately
 * absent: every texture this mod creates has exactly one mip level, so a
 * constant naming a mip filter would be a claim nobody checks.
 */
public enum Filter {
   /** texelFetch semantics. What every pass in this mod uses by default. */
   NEAREST,
   /** Bilinear. Used where a pass reads at non-integer coordinates on purpose. */
   LINEAR
}
