package neoggtu.resolutionscaler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The mod's identity: its id and its log.
 *
 * <p>THIS USED TO BE THE FABRIC ENTRY POINT, and stopped being one on 2026-09-10.
 * Every file in the shared tree names {@code ResolutionScaler.LOGGER}, so this
 * class has to compile on every supported loader -- and {@code ModInitializer},
 * which it used to implement, does not exist on Forge. The entry points now live
 * one per source set ({@code FabricEntry} on the three Fabric lines,
 * {@code ResolutionScalerForge} on the Forge one) and all of them do the same
 * thing: call {@link ClientBoot}.
 */
public final class ResolutionScaler {
   public static final String MOD_ID = "resolutionscaler";
   public static final Logger LOGGER = LoggerFactory.getLogger("resolutionscaler");

   private ResolutionScaler() {
   }
}
