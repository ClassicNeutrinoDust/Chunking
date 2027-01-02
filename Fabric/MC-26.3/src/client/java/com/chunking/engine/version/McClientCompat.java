package com.chunking.engine.version;

import com.chunking.engine.ChunkingMod;
import com.chunking.engine.scheduler.FrameGuard;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.device.DeviceType;
import com.mojang.renderpearl.api.device.GpuDevice;

// MC 26.3 client version shim
public final class McClientCompat {
    private McClientCompat() {}

    public static InputConstants.Type keyboardInputType() {
        return InputConstants.Type.KEYBOARD;
    }

    public static void probeIntegratedGpu() {
        try {
            GpuDevice dev = RenderSystem.tryGetDevice();
            if (dev == null) {
                return;
            }
            DeviceInfo info = dev.getDeviceInfo();
            if (info == null) {
                return;
            }
            DeviceType type = info.type();
            boolean igpu = FrameGuard.classifyIntegratedGpu(
                    info.vendorName(),
                    info.name(),
                    type == DeviceType.INTEGRATED || type == DeviceType.CPU,
                    type == DeviceType.DISCRETE
            );
            FrameGuard.get().setIntegratedGpu(igpu);
            ChunkingMod.LOGGER.info(
                    "Chunking GPU profile: {} ({}, type={}) -> {}",
                    info.name(), info.vendorName(), type, igpu ? "iGPU-optimized" : "discrete");
        } catch (Throwable ignored) {
        }
    }
}
