package org.vivecraft.client_vr.provider.macstream;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import net.minecraft.network.chat.Component;
import org.joml.Matrix4f;
import org.joml.Vector2i;
import org.joml.Vector2ic;
import org.vivecraft.client_vr.VRTextureTarget;
import org.vivecraft.client_vr.provider.MCVR;
import org.vivecraft.client_vr.provider.VRRenderer;
import org.vivecraft.client_vr.render.RenderConfigException;
import org.vivecraft.client_vr.render.helpers.graphics.GraphicsHelper;
import org.vivecraft.client_vr.render.helpers.graphics.OpenGLHelper;
import org.vivecraft.client_vr.settings.VRSettings;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.lwjgl.opengl.GL33C.*;

/**
 * Reads both eye textures back into a side by side image (OpenGL pixel buffers, so the GPU is not stalled)
 * and hands it to libmacvr at the start of the next frame.
 */
public class MacStreamStereoRenderer extends VRRenderer {
    private final MacStreamVR stream;
    private final Arena arena = Arena.ofShared();

    private int fbo;
    private final int[] pbo = new int[2];
    private final long[] fence = new long[2];
    private final MemorySegment[] pendingTracking = new MemorySegment[2];
    private final int[][] pendingSize = new int[2][2];
    private int pboBytes;
    private int pendingIndex = -1;
    private int nextIndex;
    private float[][] lastFov = new float[2][4];

    public MacStreamStereoRenderer(MCVR vr) {
        super(vr);
        this.stream = (MacStreamVR) vr;
        this.pendingTracking[0] = this.arena.allocate(MacStreamNative.TRACKING_SIZE);
        this.pendingTracking[1] = this.arena.allocate(MacStreamNative.TRACKING_SIZE);
    }

    @Override
    public void checkCapabilities() throws RenderConfigException {
        super.checkCapabilities();
        if (!(GraphicsHelper.INSTANCE instanceof OpenGLHelper)) {
            throw new RenderConfigException(Component.literal("MacStream"),
                Component.literal("MacStream needs the OpenGL graphics backend"));
        }
    }

    @Override
    public Vector2ic getRenderTextureSizes() {
        if (this.resolution == null) {
            int[] size = this.stream.getEyeSize();
            this.resolution = size != null ? new Vector2i(size[0], size[1]) : new Vector2i(1680, 1760);
            this.ss = -1.0F;
            VRSettings.LOGGER.info("Vivecraft: MacStream Render Res {}x{}{}", this.resolution.x(), this.resolution.y(),
                size == null ? " (default, headset not connected yet)" : "");
        }
        return this.resolution;
    }

    private void checkFovChange() {
        if (!Arrays.deepEquals(this.lastFov, this.stream.fovTan)) {
            for (int e = 0; e < 2; e++) {
                this.lastFov[e] = this.stream.fovTan[e].clone();
            }
            // force the cached projections to be rebuilt
            this.lastFarClip = 0F;
            this.lastReverseFarClip = 0F;
        }
    }

    @Override
    public Matrix4f getCachedProjectionMatrix(int eyeType, float nearClip, float farClip) {
        this.checkFovChange();
        return super.getCachedProjectionMatrix(eyeType, nearClip, farClip);
    }

    @Override
    public Matrix4f getCachedReverseProjectionMatrix(int eyeType, float nearClip, float farClip) {
        this.checkFovChange();
        return super.getCachedReverseProjectionMatrix(eyeType, nearClip, farClip);
    }

    @Override
    protected Matrix4f getProjectionMatrix(int eyeType, float nearClip, float farClip) {
        float[] f = this.stream.fovTan[eyeType]; // left, right, up, down
        return new Matrix4f().frustum(f[0] * nearClip, f[1] * nearClip, f[3] * nearClip, f[2] * nearClip,
            nearClip, farClip, RenderSystem.getDevice().getDeviceInfo().isZZeroToOne());
    }

    @Override
    public void createRenderTexture(int width, int height) {
        for (int i = 0; i < 2; i++) {
            this.framebufferEye[i] = VRTextureTarget.builder((i == 0 ? "L" : "R") + " Eye")
                .withSize(width, height)
                .withFormat(GpuFormat.RGBA8_UNORM)
                .build();
            VRSettings.LOGGER.info("Vivecraft: {}", this.framebufferEye[i]);
            GraphicsHelper.INSTANCE.checkError((i == 0 ? "Left" : "Right") + " Eye framebuffer setup");
        }
        this.lastError = GraphicsHelper.INSTANCE.checkError("create VR textures");
    }

    private void ensureBuffers(int bytes) {
        if (this.fbo == 0) {
            this.fbo = glGenFramebuffers();
            this.pbo[0] = glGenBuffers();
            this.pbo[1] = glGenBuffers();
        }
        if (this.pboBytes != bytes) {
            int prev = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
            for (int b : this.pbo) {
                glBindBuffer(GL_PIXEL_PACK_BUFFER, b);
                glBufferData(GL_PIXEL_PACK_BUFFER, bytes, GL_STREAM_READ);
            }
            glBindBuffer(GL_PIXEL_PACK_BUFFER, prev);
            this.pboBytes = bytes;
        }
    }

    @Override
    public void endFrame() {
        if (!this.stream.polled) {
            VRSettings.LOGGER.warn("Vivecraft: frame ended without polling new data first!");
        }
        this.stream.polled = false;
        if (!this.stream.haveTracking || !this.stream.isConnected()) return;

        int w = this.framebufferEye[0].width;
        int h = this.framebufferEye[0].height;
        this.ensureBuffers(w * h * 8);
        int idx = this.nextIndex;
        this.nextIndex ^= 1;
        if (this.fence[idx] != 0) {
            glDeleteSync(this.fence[idx]);
            this.fence[idx] = 0;
        }

        int prevRead = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        int prevPack = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
        int prevRowLength = glGetInteger(GL_PACK_ROW_LENGTH);
        int prevAlignment = glGetInteger(GL_PACK_ALIGNMENT);

        glBindFramebuffer(GL_READ_FRAMEBUFFER, this.fbo);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, this.pbo[idx]);
        glPixelStorei(GL_PACK_ROW_LENGTH, w * 2);
        glPixelStorei(GL_PACK_ALIGNMENT, 4);
        for (int eye = 0; eye < 2; eye++) {
            int tex = (int) GraphicsHelper.INSTANCE.getTextureHandle(this.framebufferEye[eye].getColorTexture());
            glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
            glReadBuffer(GL_COLOR_ATTACHMENT0);
            glReadPixels(0, 0, w, h, GL_BGRA, GL_UNSIGNED_INT_8_8_8_8_REV, (long) eye * w * 4);
        }
        this.fence[idx] = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        glFlush();

        glPixelStorei(GL_PACK_ROW_LENGTH, prevRowLength);
        glPixelStorei(GL_PACK_ALIGNMENT, prevAlignment);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, prevPack);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, prevRead);

        MemorySegment.copy(this.stream.frameTracking, 0, this.pendingTracking[idx], 0, MacStreamNative.TRACKING_SIZE);
        this.pendingSize[idx][0] = w;
        this.pendingSize[idx][1] = h;
        this.pendingIndex = idx;
    }

    /**
     * sends the frame read back in the last endFrame, called at the start of the next frame
     */
    public void submitPending() {
        if (this.pendingIndex < 0) return;
        int idx = this.pendingIndex;
        this.pendingIndex = -1;
        if (this.fence[idx] == 0) return;
        glClientWaitSync(this.fence[idx], GL_SYNC_FLUSH_COMMANDS_BIT, 100_000_000L);
        glDeleteSync(this.fence[idx]);
        this.fence[idx] = 0;

        int w = this.pendingSize[idx][0];
        int h = this.pendingSize[idx][1];
        int prevPack = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, this.pbo[idx]);
        ByteBuffer pixels = glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0, (long) w * h * 8, GL_MAP_READ_BIT);
        if (pixels != null) {
            this.stream.nat.submit(MemorySegment.ofBuffer(pixels), w * 2, h, w * 8, this.pendingTracking[idx],
                MacStreamNative.FLAG_FLIP_Y);
            glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
        }
        glBindBuffer(GL_PIXEL_PACK_BUFFER, prevPack);
    }

    @Override
    public boolean providesStencilMask() {
        return false;
    }

    @Override
    public String getName() {
        return "MacStream";
    }

    @Override
    public void destroy() {
        super.destroy();
        for (int i = 0; i < 2; i++) {
            if (this.fence[i] != 0) {
                glDeleteSync(this.fence[i]);
                this.fence[i] = 0;
            }
        }
        if (this.fbo != 0) {
            glDeleteFramebuffers(this.fbo);
            glDeleteBuffers(this.pbo);
            this.fbo = 0;
            this.pboBytes = 0;
        }
        this.pendingIndex = -1;
    }
}
