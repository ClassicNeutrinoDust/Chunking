package com.chunking.engine.client.mixin.ui;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.Minecraft;
import org.lwjgl.glfw.GLFW;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

// Makes the Minecraft client window 100% transparent, click-through, non-focusing, and borderless
// during automated -Dchunking.client_bench=true runs (unless -Dchunking.client_bench_hidden=false),
// avoiding Windows DWM hidden-swap stalls.
@Mixin(Minecraft.class)
public abstract class MinecraftBenchWindowMixin {
    @WrapOperation(
            method = "<init>",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/glfw/GLFW;glfwShowWindow(J)V"
            ),
            require = 0
    )
    private void chunking$keepBenchWindowHidden(long windowHandle, Operation<Void> original) {
        if (Boolean.getBoolean("chunking.client_bench")
                && Boolean.parseBoolean(System.getProperty("chunking.client_bench_hidden", "true"))) {
            GLFW.glfwSetWindowAttrib(windowHandle, GLFW.GLFW_DECORATED, GLFW.GLFW_FALSE);
            GLFW.glfwSetWindowAttrib(windowHandle, GLFW.GLFW_FLOATING, GLFW.GLFW_FALSE);
            GLFW.glfwSetWindowAttrib(windowHandle, GLFW.GLFW_FOCUS_ON_SHOW, GLFW.GLFW_FALSE);
            GLFW.glfwSetWindowAttrib(windowHandle, GLFW.GLFW_MOUSE_PASSTHROUGH, GLFW.GLFW_TRUE);
            GLFW.glfwSetWindowOpacity(windowHandle, 0.0F);
            chunking$hideFromTaskbarWin32(windowHandle);
            original.call(windowHandle);
            GLFW.glfwSetWindowOpacity(windowHandle, 0.0F);
            return;
        }
        original.call(windowHandle);
    }

    @Unique
    private static void chunking$hideFromTaskbarWin32(long windowHandle) {
        try {
            Class<?> nativeWin32 = Class.forName("org.lwjgl.glfw.GLFWNativeWin32");
            long hwnd = (long) nativeWin32.getMethod("glfwGetWin32Window", long.class).invoke(null, windowHandle);
            if (hwnd == 0L) {
                return;
            }
            Class<?> user32 = Class.forName("org.lwjgl.system.windows.User32");
            int gwlExStyle = -20;
            long wsExToolWindow = 0x00000080L;
            long wsExNoActivate = 0x08000000L;
            long exStyle = (long) user32.getMethod("GetWindowLongPtr", long.class, int.class).invoke(null, hwnd, gwlExStyle);
            long next = exStyle | wsExToolWindow | wsExNoActivate;
            user32.getMethod("SetWindowLongPtr", long.class, int.class, long.class).invoke(null, hwnd, gwlExStyle, next);
        } catch (Throwable ignored) {
        }
    }
}
