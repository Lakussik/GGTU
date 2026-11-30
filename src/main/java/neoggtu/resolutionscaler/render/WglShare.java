package neoggtu.resolutionscaler.render;

import java.lang.reflect.Method;
import java.nio.IntBuffer;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL32C;
import org.lwjgl.system.JNI;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.Platform;

/**
 * A second OpenGL context that shares objects with the game's, made on Windows
 * through WGL -- the one layer every version of this mod has in common. 1.21.11
 * opens its window with GLFW and 26.3 with SDL3, but on Windows both end in a
 * WGL context on a window DC, and the current DC and context can be read from
 * whichever thread has them current. Nothing here knows about Minecraft, so
 * {@code tools/AsyncWgl.java} drives it outside the game.
 *
 * <p>Why a second context at all is in {@link AsyncPresenter}'s header.
 */
public final class WglShare {
   private static final int WGL_CONTEXT_MAJOR_VERSION_ARB = 0x2091;
   private static final int WGL_CONTEXT_MINOR_VERSION_ARB = 0x2092;
   private static final int WGL_CONTEXT_FLAGS_ARB = 0x2094;
   private static final int WGL_CONTEXT_PROFILE_MASK_ARB = 0x9126;
   private static final int WGL_CONTEXT_DEBUG_BIT_ARB = 0x0001;
   private static final int WGL_CONTEXT_FORWARD_COMPATIBLE_BIT_ARB = 0x0002;
   private static final int GL_CONTEXT_PROFILE_MASK = 0x9126;
   private static final int GL_CONTEXT_FLAG_FORWARD_COMPATIBLE_BIT = 0x0001;
   private static final int GL_CONTEXT_FLAG_DEBUG_BIT = 0x0002;

   /** The game's window DC, and the context made to share with the game's. */
   public final long hdc;
   public final long context;
   /** The game context's swap interval, which this one copies; -1 if it could not be read. */
   public final int swapInterval;
   private final long setSwapInterval;

   private WglShare(long hdc, long context, int swapInterval, long setSwapInterval) {
      this.hdc = hdc;
      this.context = context;
      this.swapInterval = swapInterval;
      this.setSwapInterval = setSwapInterval;
   }

   public static boolean isSupportedPlatform() {
      return Platform.get() == Platform.WINDOWS;
   }

   /**
    * Make a context sharing with the one current on THIS thread, with the same
    * version, profile and flags. Must run on the game's render thread.
    *
    * @throws IllegalStateException with the reason, if anything is missing
    */
   public static WglShare createFromCurrent() {
      if (!isSupportedPlatform()) {
         throw new IllegalStateException("не Windows");
      }

      long hdc = Win.currentDc();
      long game = Win.currentContext();
      if (hdc == 0L || game == 0L) {
         throw new IllegalStateException("на этом потоке нет текущего контекста WGL");
      }

      long create = Win.procAddress("wglCreateContextAttribsARB");
      if (create == 0L) {
         throw new IllegalStateException("нет wglCreateContextAttribsARB");
      }

      int major = GL11C.glGetInteger(GL30C.GL_MAJOR_VERSION);
      int minor = GL11C.glGetInteger(GL30C.GL_MINOR_VERSION);
      int profile = GL11C.glGetInteger(GL_CONTEXT_PROFILE_MASK);
      int glFlags = GL11C.glGetInteger(GL30C.GL_CONTEXT_FLAGS);
      int wglFlags = ((glFlags & GL_CONTEXT_FLAG_FORWARD_COMPATIBLE_BIT) != 0 ? WGL_CONTEXT_FORWARD_COMPATIBLE_BIT_ARB : 0)
         | ((glFlags & GL_CONTEXT_FLAG_DEBUG_BIT) != 0 ? WGL_CONTEXT_DEBUG_BIT_ARB : 0);
      long context;
      try (MemoryStack stack = MemoryStack.stackPush()) {
         IntBuffer attribs = stack.mallocInt(9);
         attribs.put(WGL_CONTEXT_MAJOR_VERSION_ARB).put(major);
         attribs.put(WGL_CONTEXT_MINOR_VERSION_ARB).put(minor);
         attribs.put(WGL_CONTEXT_FLAGS_ARB).put(wglFlags);
         attribs.put(WGL_CONTEXT_PROFILE_MASK_ARB).put(profile == 0 ? 1 : profile);
         attribs.put(0);
         attribs.flip();
         context = JNI.callPPPP(hdc, game, MemoryUtil.memAddress(attribs), create);
      }

      if (context == 0L) {
         throw new IllegalStateException("wglCreateContextAttribsARB вернул 0 (GL " + major + "." + minor + ", профиль " + profile + ")");
      }

      long getInterval = Win.procAddress("wglGetSwapIntervalEXT");
      long setInterval = Win.procAddress("wglSwapIntervalEXT");
      int interval = getInterval != 0L ? JNI.callI(getInterval) : -1;
      return new WglShare(hdc, context, interval, setInterval);
   }

   /** Make the shared context current on the calling thread, on the game's window. */
   public boolean makeCurrent() {
      return Win.makeCurrent(this.hdc, this.context);
   }

   /** Release whatever is current on the calling thread. */
   public static void release() {
      Win.makeCurrent(0L, 0L);
   }

   /** Copy the game's swap interval onto this context. Call with this context current. */
   public void applySwapInterval() {
      if (this.setSwapInterval != 0L && this.swapInterval >= 0) {
         JNI.callI(this.swapInterval, this.setSwapInterval);
      }
   }

   /** Publish the window's back buffer. */
   public boolean swapBuffers() {
      return Win.swapBuffers(this.hdc);
   }

   public void destroy() {
      Win.deleteContext(this.context);
   }

   /** A fence behind everything this thread's context has submitted. */
   public static long fence() {
      return GL32C.glFenceSync(GL32C.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
   }

   /**
    * THE WINDOWS BINDINGS DIFFER BY LWJGL VERSION. 3.3 (1.21.11, 1.20.1) has
    * {@code wglMakeCurrent(long, long)}; 3.4 (26.x) put an {@code IntBuffer} for
    * the last-error code in front of every call that can fail --
    * {@code wglMakeCurrent(IntBuffer, long, long)} -- and a direct call compiles
    * against exactly one of them. So each is resolved once, whichever exists,
    * and the 3.4 form is given a null buffer. Nested so that nothing of WGL is
    * even looked at before the platform check.
    */
   private static final class Win {
      private static final Fn GET_CURRENT_DC = Fn.of("org.lwjgl.opengl.WGL", "wglGetCurrentDC");
      private static final Fn GET_CURRENT_CONTEXT = Fn.of("org.lwjgl.opengl.WGL", "wglGetCurrentContext");
      private static final Fn GET_PROC_ADDRESS = Fn.of("org.lwjgl.opengl.WGL", "wglGetProcAddress", CharSequence.class);
      private static final Fn MAKE_CURRENT = Fn.of("org.lwjgl.opengl.WGL", "wglMakeCurrent", long.class, long.class);
      private static final Fn DELETE_CONTEXT = Fn.of("org.lwjgl.opengl.WGL", "wglDeleteContext", long.class);
      private static final Fn SWAP_BUFFERS = Fn.of("org.lwjgl.system.windows.GDI32", "SwapBuffers", long.class);

      static long currentDc() {
         return (Long)GET_CURRENT_DC.call();
      }

      static long currentContext() {
         return (Long)GET_CURRENT_CONTEXT.call();
      }

      static long procAddress(String name) {
         return (Long)GET_PROC_ADDRESS.call(name);
      }

      static boolean makeCurrent(long hdc, long context) {
         return (Boolean)MAKE_CURRENT.call(hdc, context);
      }

      static boolean deleteContext(long context) {
         return (Boolean)DELETE_CONTEXT.call(context);
      }

      static boolean swapBuffers(long hdc) {
         return (Boolean)SWAP_BUFFERS.call(hdc);
      }
   }

   /** One binding, in whichever of the two shapes this LWJGL has. */
   private static final class Fn {
      private final Method method;
      private final boolean errorBuffer;

      private Fn(Method method, boolean errorBuffer) {
         this.method = method;
         this.errorBuffer = errorBuffer;
      }

      static Fn of(String owner, String name, Class<?>... params) {
         try {
            Class<?> type = Class.forName(owner);
            try {
               return new Fn(type.getMethod(name, params), false);
            } catch (NoSuchMethodException e) {
               Class<?>[] withError = new Class<?>[params.length + 1];
               withError[0] = IntBuffer.class;
               System.arraycopy(params, 0, withError, 1, params.length);
               return new Fn(type.getMethod(name, withError), true);
            }
         } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("нет " + owner + "." + name, e);
         }
      }

      Object call(Object... args) {
         try {
            if (!this.errorBuffer) {
               return this.method.invoke(null, args);
            }

            Object[] withError = new Object[args.length + 1];
            System.arraycopy(args, 0, withError, 1, args.length);
            return this.method.invoke(null, withError);
         } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(this.method.getName(), e);
         }
      }
   }
}
