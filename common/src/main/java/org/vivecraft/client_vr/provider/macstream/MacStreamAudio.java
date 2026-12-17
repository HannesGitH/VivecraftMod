package org.vivecraft.client_vr.provider.macstream;

import net.minecraft.client.Minecraft;
import org.lwjgl.BufferUtils;
import org.lwjgl.openal.ALC10;
import org.lwjgl.openal.SOFTLoopback;
import org.vivecraft.client_vr.settings.VRSettings;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.IntBuffer;
import java.util.concurrent.locks.LockSupport;

/**
 * Sends the game's audio to the headset: while a headset is connected the sound engine is reopened on an
 * OpenAL Soft loopback device, which a thread renders in real time and hands to the native side as 48 kHz
 * stereo 16 bit PCM. Without a headset the normal output device is used.
 */
public final class MacStreamAudio {
    public static final int RATE = 48000;
    private static final int CHUNK = 480; // 10 ms

    private static volatile boolean routeToHeadset;
    private static volatile long loopbackDevice;
    private static Thread renderThread;
    private static volatile boolean rendering;

    private MacStreamAudio() {}

    /**
     * switches the sound engine between the headset and the Mac's own output, call on the main thread
     */
    public static void setRouteToHeadset(boolean toHeadset) {
        if (routeToHeadset == toHeadset) return;
        routeToHeadset = toHeadset;
        VRSettings.LOGGER.info("Vivecraft: MacStream sending game audio to the {}", toHeadset ? "headset" : "Mac");
        Minecraft.getInstance().getSoundManager().reload();
    }

    /**
     * @return a loopback device to use instead of a real output, or 0 to open the normal one
     */
    public static long openDevice() {
        if (!routeToHeadset) return 0;
        long device = SOFTLoopback.alcLoopbackOpenDeviceSOFT((CharSequence) null);
        if (device == 0) {
            VRSettings.LOGGER.error("Vivecraft: MacStream could not open an OpenAL loopback device");
            return 0;
        }
        if (!SOFTLoopback.alcIsRenderFormatSupportedSOFT(device, RATE, SOFTLoopback.ALC_STEREO_SOFT,
            SOFTLoopback.ALC_SHORT_SOFT))
        {
            VRSettings.LOGGER.error("Vivecraft: MacStream loopback device does not support 48 kHz stereo 16 bit");
            ALC10.alcCloseDevice(device);
            return 0;
        }
        loopbackDevice = device;
        return device;
    }

    /**
     * adds the render format to the context attributes when the device is our loopback device
     */
    public static IntBuffer contextAttributes(long device, IntBuffer vanilla) {
        if (device == 0 || device != loopbackDevice) return vanilla;
        IntBuffer attr = BufferUtils.createIntBuffer(vanilla.remaining() + 8);
        for (int i = vanilla.position(); i + 1 < vanilla.limit() && vanilla.get(i) != 0; i += 2) {
            attr.put(vanilla.get(i)).put(vanilla.get(i + 1));
        }
        attr.put(SOFTLoopback.ALC_FORMAT_CHANNELS_SOFT).put(SOFTLoopback.ALC_STEREO_SOFT);
        attr.put(SOFTLoopback.ALC_FORMAT_TYPE_SOFT).put(SOFTLoopback.ALC_SHORT_SOFT);
        attr.put(ALC10.ALC_FREQUENCY).put(RATE);
        return attr.put(0).flip();
    }

    /**
     * called once the context exists, starts rendering when it is our loopback device
     */
    public static synchronized void deviceReady(long device) {
        if (device == 0 || device != loopbackDevice) return;
        rendering = true;
        renderThread = new Thread(() -> render(device), "Vivecraft MacStream audio");
        renderThread.setDaemon(true);
        renderThread.setPriority(Thread.MAX_PRIORITY);
        renderThread.start();
    }

    /**
     * called before the device is closed
     */
    public static synchronized void deviceClosing(long device) {
        if (device == 0 || device != loopbackDevice) return;
        rendering = false;
        if (renderThread != null) {
            try {
                renderThread.join(1000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            renderThread = null;
        }
        loopbackDevice = 0;
    }

    private static void render(long device) {
        MacStreamNative nat;
        try {
            nat = MacStreamNative.get();
        } catch (Exception e) {
            VRSettings.LOGGER.error("Vivecraft: MacStream audio has no native library:", e);
            return;
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate(CHUNK * 4L);
            long start = System.nanoTime();
            long rendered = 0;
            while (rendering) {
                long due = (System.nanoTime() - start) * RATE / 1_000_000_000L;
                if (due - rendered > RATE / 5) {
                    // fell far behind (the game hung), skip ahead instead of bursting
                    rendered = due - CHUNK;
                }
                if (due - rendered >= CHUNK) {
                    SOFTLoopback.nalcRenderSamplesSOFT(device, buf.address(), CHUNK);
                    rendered += CHUNK;
                    nat.audio(buf, CHUNK);
                } else {
                    LockSupport.parkNanos(2_000_000L);
                }
            }
        }
    }
}
