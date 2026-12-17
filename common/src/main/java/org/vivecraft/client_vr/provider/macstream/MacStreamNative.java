package org.vivecraft.client_vr.provider.macstream;

import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import static java.lang.foreign.ValueLayout.*;

/**
 * Java bindings (FFM) for libmacvr, the native side of the Mac -> Quest streaming backend.
 * The library is shipped inside the mod jar and extracted to a temp file on first use.
 */
public final class MacStreamNative {
    public static final int TRACKING_SIZE = 272;
    public static final int FLAG_FLIP_Y = 2;

    private static MacStreamNative INSTANCE;

    private final MethodHandle start;
    private final MethodHandle status;
    private final MethodHandle waitTracking;
    private final MethodHandle submit;
    private final MethodHandle haptic;
    private final MethodHandle stats;
    private final MethodHandle setWireless;
    private final MethodHandle audio;
    private final Arena arena = Arena.ofShared();
    private final MemorySegment statusBuf = this.arena.allocate(JAVA_INT, 4);
    private final MemorySegment statsBuf = this.arena.allocate(1024);

    private MacStreamNative(Path lib) {
        Linker linker = Linker.nativeLinker();
        SymbolLookup lookup = SymbolLookup.libraryLookup(lib, Arena.global());
        this.start = linker.downcallHandle(lookup.findOrThrow("macvr_start"),
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT));
        this.status = linker.downcallHandle(lookup.findOrThrow("macvr_status"),
            FunctionDescriptor.ofVoid(ADDRESS));
        this.waitTracking = linker.downcallHandle(lookup.findOrThrow("macvr_wait_tracking"),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
        this.submit = linker.downcallHandle(lookup.findOrThrow("macvr_submit"),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT));
        this.haptic = linker.downcallHandle(lookup.findOrThrow("macvr_haptic"),
            FunctionDescriptor.ofVoid(JAVA_INT, JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT));
        this.stats = linker.downcallHandle(lookup.findOrThrow("macvr_stats"),
            FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT));
        this.setWireless = linker.downcallHandle(lookup.findOrThrow("macvr_set_wireless"),
            FunctionDescriptor.of(JAVA_INT, JAVA_INT));
        this.audio = linker.downcallHandle(lookup.findOrThrow("macvr_audio"),
            FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT), Linker.Option.critical(false));
    }

    /**
     * loads the native library, from MACVR_LIB if set, else from the mod jar
     */
    public static synchronized MacStreamNative get() throws IOException {
        if (INSTANCE == null) {
            String override = System.getenv("MACVR_LIB");
            Path lib;
            if (override != null && !override.isEmpty()) {
                lib = Path.of(override);
            } else {
                lib = Files.createTempFile("libmacvr", ".dylib");
                lib.toFile().deleteOnExit();
                try (InputStream in = MacStreamNative.class.getResourceAsStream("/natives/macos/libmacvr.dylib")) {
                    if (in == null) {
                        throw new IOException("libmacvr.dylib is missing from the mod jar");
                    }
                    Files.copy(in, lib, StandardCopyOption.REPLACE_EXISTING);
                }
            }
            INSTANCE = new MacStreamNative(lib);
        }
        return INSTANCE;
    }

    public boolean start(int port, int bitrateMbps) {
        try {
            return (int) this.start.invokeExact(port, bitrateMbps) == 1;
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * @return {connected, eyeWidth, eyeHeight, refreshRate * 100}
     */
    public int[] status() {
        try {
            this.status.invokeExact(this.statusBuf);
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
        return this.statusBuf.toArray(JAVA_INT);
    }

    /**
     * copies the newest tracking message into {@code out}
     *
     * @return 1 if it is new, 0 if no new one arrived before the timeout, -1 if there is none
     */
    public int waitTracking(MemorySegment out, int timeoutMs) {
        try {
            return (int) this.waitTracking.invokeExact(out, timeoutMs);
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * hands a side by side BGRA image to the encoder
     *
     * @return 1 if queued, 0 if dropped because the encoder is busy, -1 if no headset is connected
     */
    public int submit(MemorySegment pixels, int width, int height, int rowBytes, MemorySegment tracking, int flags) {
        try {
            return (int) this.submit.invokeExact(pixels, width, height, rowBytes, tracking, flags);
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * @param hand 0 = left, 1 = right
     */
    public void haptic(int hand, float durationSeconds, float frequency, float amplitude) {
        try {
            this.haptic.invokeExact(hand, durationSeconds, frequency, amplitude);
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * switches between USB only and USB + Wi-Fi (listen on all interfaces, answer headset discovery)
     *
     * @return false if the port could not be opened
     */
    public boolean setWireless(boolean on) {
        try {
            return (int) this.setWireless.invokeExact(on ? 1 : 0) == 1;
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * sends interleaved 48 kHz stereo 16 bit PCM to the headset, if one is connected
     */
    public void audio(MemorySegment pcm, int frames) {
        try {
            this.audio.invokeExact(pcm, frames);
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    public String stats() {
        try {
            this.stats.invokeExact(this.statsBuf, 1024);
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
        return this.statsBuf.getString(0);
    }
}
