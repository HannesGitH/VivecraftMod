package org.vivecraft.client_vr.provider.macstream;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.util.profiling.Profiler;
import org.joml.*;
import org.lwjgl.sdl.SDLMouse;
import org.vivecraft.client.VivecraftVRMod;
import org.vivecraft.client.gui.screens.FBTCalibrationScreen;
import org.vivecraft.client_vr.ClientDataHolderVR;
import org.vivecraft.client_vr.gameplay.screenhandlers.GuiHandler;
import org.vivecraft.client_vr.gameplay.screenhandlers.KeyboardHandler;
import org.vivecraft.client_vr.gameplay.screenhandlers.RadialHandler;
import org.vivecraft.client_vr.provider.*;
import org.vivecraft.client_vr.provider.openvr_lwjgl.VRInputAction;
import org.vivecraft.client_vr.provider.openvr_lwjgl.control.TrackpadSwipeSampler;
import org.vivecraft.client_vr.provider.openvr_lwjgl.control.VRInputActionSet;
import org.vivecraft.client_vr.render.RenderConfigException;
import org.vivecraft.client_vr.settings.VRSettings;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.Math;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * MCVR implementation that streams to a Quest headset running the MacVR Stream app.
 * Tracking comes in over the network, frames go out as HEVC video (see libmacvr).
 * Made for macOS, where neither OpenVR nor an OpenXR runtime exists.
 */
public class MacStreamVR extends MCVR {
    public static final int PORT = 9944;

    // origins: 0 is "invalid" for Vivecraft
    private static final long ORIGIN_LEFT = 1;
    private static final long ORIGIN_RIGHT = 2;

    // protocol hand indices
    private static final int HAND_LEFT = 0;
    private static final int HAND_RIGHT = 1;

    private static final ValueLayout.OfFloat F = ValueLayout.JAVA_FLOAT_UNALIGNED;
    private static final ValueLayout.OfInt I = ValueLayout.JAVA_INT_UNALIGNED;

    protected static MacStreamVR OME;

    MacStreamNative nat;
    private final Arena arena = Arena.ofShared();
    // newest tracking data, and the one the current frame is rendered with
    final MemorySegment tracking = this.arena.allocate(MacStreamNative.TRACKING_SIZE);
    final MemorySegment frameTracking = this.arena.allocate(MacStreamNative.TRACKING_SIZE);
    boolean haveTracking;
    boolean polled;

    // per-eye field of view as tangents (left, right, up, down), from the headset
    final float[][] fovTan = {{-1.0F, 1.0F, 1.0F, -1.0F}, {-1.0F, 1.0F, 1.0F, -1.0F}};
    private float ipd = 0.064F;

    private final Matrix4f[] tipTransform = {new Matrix4f(), new Matrix4f()};
    private final Matrix4f[] gripTransform = {new Matrix4f(), new Matrix4f()};

    // input
    private final Hand[] hands = {new Hand(), new Hand()};
    private final List<Binding> bindings = new ArrayList<>();
    private final Map<VRInputActionSet, Set<VRInputAction>> unpressedSetKeys = new EnumMap<>(VRInputActionSet.class);
    private List<VRInputActionSet> activeActionSets = new ArrayList<>();
    private final Map<String, TrackpadSwipeSampler> trackpadSwipeSamplers = new HashMap<>();
    private long lastStatsLog;

    public MacStreamVR(Minecraft mc, ClientDataHolderVR dh) {
        super(mc, dh, VivecraftVRMod.INSTANCE);
        OME = this;
        this.hapticScheduler = new MacStreamHapticScheduler(this);
        for (VRInputActionSet set : VRInputActionSet.values()) {
            this.unpressedSetKeys.put(set, new HashSet<>());
        }
    }

    public static MacStreamVR get() {
        return OME;
    }

    @Override
    public String getName() {
        return "MacStream";
    }

    @Override
    public String getRuntimeName() {
        return "MacVR Stream";
    }

    @Override
    public boolean init() throws RenderConfigException {
        if (this.initialized) return true;
        try {
            this.nat = MacStreamNative.get();
            if (!this.nat.start(PORT, Integer.getInteger("macvr.bitrate", 150))) {
                this.initStatus = "could not listen on port " + PORT;
                return false;
            }
        } catch (Throwable e) {
            VRSettings.LOGGER.error("Vivecraft: MacStream init failed:", e);
            this.initStatus = e.getMessage();
            return false;
        }
        this.applyWirelessSetting();
        VRSettings.LOGGER.info("Vivecraft: MacStream listening on port {} ({}), waiting for the headset", PORT,
            this.dh.vrSettings.macStreamWireless ? "USB and Wi-Fi" : "USB only");

        this.headIsTracking = false;
        this.hmdPose.identity();
        this.hmdPose.m31(1.62F);
        this.populateInputActions();
        this.loadBindings();
        this.initialized = true;
        this.initSuccess = true;
        return true;
    }

    @Override
    public void destroy() {
        MacStreamAudio.setRouteToHeadset(false);
        super.destroy();
        this.initialized = false;
    }

    public boolean isConnected() {
        return this.nat != null && this.nat.status()[0] == 1;
    }

    /**
     * @return {eye width, eye height} the headset asked for, or null when unknown
     */
    public int[] getEyeSize() {
        int[] s = this.nat.status();
        return s[1] > 0 && s[2] > 0 ? new int[]{s[1], s[2]} : null;
    }

    @Override
    public void poll(long frameIndex) {
        if (!this.initialized) return;
        Profiler.get().push("macstreamSubmit");
        // the previous frame's pixels should be ready by now
        if (this.dh.vrRenderer instanceof MacStreamStereoRenderer renderer) {
            renderer.submitPending();
        }

        Profiler.get().popPush("macstreamWaitTracking");
        // wait for the headset's next pose, this paces the game to the headset's refresh rate
        int result = this.nat.waitTracking(this.tracking, this.haveTracking ? 25 : 0);
        if (result >= 0) {
            this.haveTracking = true;
        }
        MemorySegment.copy(this.tracking, 0, this.frameTracking, 0, MacStreamNative.TRACKING_SIZE);
        // game audio goes to the headset while one is connected
        MacStreamAudio.setRouteToHeadset(this.isConnected());

        Profiler.get().popPush("updatePose");
        this.updatePose();
        Profiler.get().popPush("processInputs");
        this.readInputs();
        this.processInputs();
        Profiler.get().popPush("hmdSampling");
        this.hmdSampling();
        Profiler.get().pop();
        this.polled = true;

        if (System.currentTimeMillis() - this.lastStatsLog > 10000) {
            this.lastStatsLog = System.currentTimeMillis();
            VRSettings.LOGGER.info("Vivecraft: MacStream {}", this.nat.stats().replace('\n', ' '));
        }
    }

    // ------------------------------------------------------------------ poses

    private static Quaternionf quat(MemorySegment m, long o) {
        return new Quaternionf(m.get(F, o), m.get(F, o + 4), m.get(F, o + 8), m.get(F, o + 12));
    }

    private static Vector3f vec(MemorySegment m, long o) {
        return new Vector3f(m.get(F, o), m.get(F, o + 4), m.get(F, o + 8));
    }

    private static Matrix4f pose(MemorySegment m, long o) {
        return new Matrix4f().translationRotate(vec(m, o + 16), quat(m, o));
    }

    private void updatePose() {
        if (!this.haveTracking) {
            this.headIsTracking = false;
            this.updateAim();
            return;
        }
        MemorySegment t = this.frameTracking;
        // views at offset 24, 44 bytes each: quat(16) pos(12) fov(16)
        Quaternionf q0 = quat(t, 24);
        Vector3f p0 = vec(t, 24 + 16);
        Quaternionf q1 = quat(t, 68);
        Vector3f p1 = vec(t, 68 + 16);
        for (int e = 0; e < 2; e++) {
            long o = 24 + e * 44 + 28;
            for (int k = 0; k < 4; k++) {
                this.fovTan[e][k] = (float) Math.tan(t.get(F, o + k * 4L));
            }
        }

        Vector3f head = new Vector3f(p0).add(p1).mul(0.5F);
        this.hmdPose.translationRotate(head, q0);
        this.headIsTracking = true;
        this.ipd = p0.distance(p1);

        // eye to head transforms
        Matrix4f headInv = new Matrix4f(this.hmdPose).invert();
        headInv.mul(new Matrix4f().translationRotate(p0, q0), this.hmdPoseLeftEye);
        headInv.mul(new Matrix4f().translationRotate(p1, q1), this.hmdPoseRightEye);

        // controllers at offset 112, 80 bytes each: flags, aim pose (28), grip pose (28), buttons, 4 floats
        boolean reverse = this.dh.vrSettings.reverseHands;
        for (int hand = 0; hand < 2; hand++) {
            long o = 112 + hand * 80L;
            int flags = t.get(I, o);
            int controller = (hand == HAND_RIGHT) != reverse ? RIGHT_CONTROLLER : LEFT_CONTROLLER;
            boolean aimValid = (flags & 1) != 0;
            this.controllerTracking[controller] = aimValid;
            if (aimValid) {
                Matrix4f aim = pose(t, o + 4);
                this.controllerPose[controller].set(aim);
                this.deviceSource[controller].set(DeviceSource.Source.OPENVR, controller);
                // tip is the aim pose itself, handgrip is the grip pose relative to it
                this.tipTransform[controller].identity();
                if ((flags & 2) != 0) {
                    new Matrix4f(aim).invert().mul(pose(t, o + 32), this.gripTransform[controller]);
                }
            } else {
                this.deviceSource[controller].reset();
            }
        }
        this.updateAim();
    }

    @Override
    public Matrix4fc getControllerComponentTransform(int controllerIndex, String componentName) {
        if (controllerIndex > 1) return new Matrix4f();
        return switch (componentName) {
            case "tip" -> this.tipTransform[controllerIndex];
            case "handgrip" -> this.gripTransform[controllerIndex];
            default -> new Matrix4f();
        };
    }

    @Override
    public void refreshControllerTransforms() {}

    @Override
    public Vector2fc getPlayAreaSize() {
        return new Vector2f(2.0F);
    }

    @Override
    public boolean isActive() {
        // checked every tick, also while no headset is connected (poll() isn't), so the sound returns to the Mac
        boolean connected = this.isConnected();
        MacStreamAudio.setRouteToHeadset(connected);
        return connected;
    }

    @Override
    public float getIPD() {
        return this.ipd;
    }

    @Override
    public boolean capFPS() {
        // without a headset nothing paces the game
        return !this.haveTracking;
    }

    // ------------------------------------------------------------------ input

    /**
     * physical state of one controller
     */
    private static class Hand {
        float trigger, squeeze, thumbX, thumbY;
        int buttons;
        // button states derived with hysteresis
        boolean triggerDown, squeezeDown;
    }

    /**
     * one entry of a SteamVR style binding file
     */
    private record Binding(String set, int hand, String input, String mode, Map<String, String> outputs,
                           BindingState state) {}

    private static class BindingState {
        boolean toggled;
        boolean wasDown;
        long downSince;
        boolean shortPulse;
        long lastScroll;
        int scrollDir;
    }

    private void loadBindings() {
        this.bindings.clear();
        String rev = this.dh.vrSettings.reverseHands && this.dh.vrSettings.swapControls ? "_reversed" : "";
        String file = "/assets/vivecraft/input/oculus_defaults" + rev + ".json";
        try (InputStream in = MacStreamVR.class.getResourceAsStream(file)) {
            if (in == null) throw new IllegalStateException("missing " + file);
            JsonObject root = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
            for (Map.Entry<String, JsonElement> set : root.getAsJsonObject("bindings").entrySet()) {
                JsonObject setObj = set.getValue().getAsJsonObject();
                if (!setObj.has("sources")) continue;
                for (JsonElement s : setObj.getAsJsonArray("sources")) {
                    JsonObject src = s.getAsJsonObject();
                    String path = src.get("path").getAsString(); // /user/hand/left/input/trigger
                    String[] parts = path.split("/");
                    if (parts.length < 6) continue;
                    int hand = parts[3].equals("left") ? HAND_LEFT : HAND_RIGHT;
                    Map<String, String> outputs = new HashMap<>();
                    for (Map.Entry<String, JsonElement> in2 : src.getAsJsonObject("inputs").entrySet()) {
                        // SteamVR action names are case-insensitive, the KeyMapping names are camelCase
                        outputs.put(in2.getKey(), in2.getValue().getAsJsonObject().get("output").getAsString()
                            .toLowerCase(Locale.ROOT));
                    }
                    if (outputs.isEmpty()) continue;
                    this.bindings.add(new Binding(set.getKey(), hand, parts[5], src.get("mode").getAsString(),
                        outputs, new BindingState()));
                }
            }
            VRSettings.LOGGER.info("Vivecraft: MacStream loaded {} bindings from {}", this.bindings.size(), file);
        } catch (Exception e) {
            VRSettings.LOGGER.error("Vivecraft: MacStream could not load bindings:", e);
        }
    }

    private void readHands() {
        MemorySegment t = this.frameTracking;
        for (int hand = 0; hand < 2; hand++) {
            long o = 112 + hand * 80L;
            Hand h = this.hands[hand];
            h.buttons = t.get(I, o + 60);
            h.trigger = t.get(F, o + 64);
            h.squeeze = t.get(F, o + 68);
            h.thumbX = t.get(F, o + 72);
            h.thumbY = t.get(F, o + 76);
            h.triggerDown = h.triggerDown ? h.trigger > 0.4F : h.trigger > 0.7F;
            h.squeezeDown = h.squeezeDown ? h.squeeze > 0.4F : h.squeeze > 0.7F;
        }
    }

    /**
     * @return pressed state of a digital input of a controller
     */
    private boolean digital(Hand h, int hand, String input) {
        return switch (input) {
            case "trigger" -> h.triggerDown;
            case "grip" -> h.squeezeDown;
            case "a", "x" -> (h.buttons & 1) != 0;
            case "b", "y" -> (h.buttons & 2) != 0;
            case "system", "menu" -> (h.buttons & 4) != 0;
            case "joystick", "thumbstick" -> (h.buttons & 8) != 0;
            default -> false;
        };
    }

    /**
     * @return the controller an action origin belongs to, null for no origin
     */
    public ControllerType getOriginControllerType(long origin) {
        if (origin != ORIGIN_LEFT && origin != ORIGIN_RIGHT) return null;
        boolean right = (origin == ORIGIN_RIGHT) != this.dh.vrSettings.reverseHands;
        return right ? ControllerType.RIGHT : ControllerType.LEFT;
    }

    /**
     * applies the "Quest Wi-Fi Streaming" setting to the running server
     */
    public void applyWirelessSetting() {
        if (this.nat != null && !this.nat.setWireless(this.dh.vrSettings.macStreamWireless)) {
            VRSettings.LOGGER.error("Vivecraft: MacStream could not reopen port {}", PORT);
        }
    }

    private boolean isSetActive(String setName) {
        for (VRInputActionSet set : this.activeActionSets) {
            if (set.name.equalsIgnoreCase(setName)) return true;
        }
        return false;
    }

    private void updateActiveActionSets() {
        ArrayList<VRInputActionSet> activeSets = new ArrayList<>();
        activeSets.add(VRInputActionSet.GLOBAL);
        activeSets.add(VRInputActionSet.MOD);
        activeSets.add(VRInputActionSet.MIXED_REALITY);
        activeSets.add(VRInputActionSet.TECHNICAL);

        if (this.mc.gui.screen() == null) {
            activeSets.add(VRInputActionSet.INGAME);
            activeSets.add(VRInputActionSet.CONTEXTUAL);
        } else {
            activeSets.add(VRInputActionSet.GUI);
            if (ClientDataHolderVR.getInstance().vrSettings.ingameBindingsInGui) {
                activeSets.add(VRInputActionSet.INGAME);
            }
            if (this.mc.gui.screen() instanceof FBTCalibrationScreen) {
                activeSets.add(VRInputActionSet.CONTEXTUAL);
            }
        }

        if (KeyboardHandler.SHOWING || RadialHandler.isShowing()) {
            activeSets.add(VRInputActionSet.KEYBOARD);
        }

        this.activeActionSets.removeAll(activeSets);
        for (VRInputActionSet set : this.activeActionSets) {
            this.unpressedSetKeys.get(set).clear();
        }
        this.activeActionSets = activeSets;
    }

    /**
     * translates the controller state into VRInputAction data, the way SteamVR would with Vivecraft's
     * default Oculus Touch bindings
     */
    private void readInputs() {
        this.readHands();
        this.updateActiveActionSets();

        // collect new states: action name -> per ControllerType data
        Map<String, boolean[]> digitalState = new HashMap<>();
        Map<String, boolean[]> digitalActive = new HashMap<>();
        Map<String, float[][]> analogState = new HashMap<>();
        Map<String, long[]> origins = new HashMap<>();
        boolean reverse = this.dh.vrSettings.reverseHands;
        long now = System.currentTimeMillis();

        for (Binding b : this.bindings) {
            if (!this.isSetActive(b.set())) continue;
            Hand h = this.hands[b.hand()];
            int ct = ((b.hand() == HAND_RIGHT) != reverse ? ControllerType.RIGHT : ControllerType.LEFT).ordinal();
            long origin = b.hand() == HAND_LEFT ? ORIGIN_LEFT : ORIGIN_RIGHT;
            BindingState s = b.state();
            boolean down = this.digital(h, b.hand(), b.input());

            for (Map.Entry<String, String> out : b.outputs().entrySet()) {
                String name = out.getValue();
                digitalActive.computeIfAbsent(name, k -> new boolean[2])[ct] = true;
                origins.computeIfAbsent(name, k -> new long[2])[ct] = origin;
                boolean[] ds = digitalState.computeIfAbsent(name, k -> new boolean[2]);
                float[][] as = analogState.computeIfAbsent(name, k -> new float[2][2]);
                switch (b.mode() + ":" + out.getKey()) {
                    case "button:click" -> {
                        if (b.outputs().containsKey("long")) {
                            // click fires on a short press, when released
                            ds[ct] |= s.shortPulse;
                        } else {
                            ds[ct] |= down;
                        }
                    }
                    case "button:long" -> ds[ct] |= down && now - s.downSince > 600;
                    case "trigger:pull" -> as[ct][0] = Math.max(as[ct][0], b.input().equals("grip") ? h.squeeze : h.trigger);
                    case "trigger:click" -> ds[ct] |= down;
                    case "joystick:position" -> {
                        as[ct][0] = h.thumbX;
                        as[ct][1] = h.thumbY;
                    }
                    case "joystick:click" -> ds[ct] |= (h.buttons & 8) != 0;
                    case "toggle_button:click" -> ds[ct] |= s.toggled;
                    case "scroll:scroll" -> {
                        int dir = h.thumbY > 0.7F ? 1 : h.thumbY < -0.7F ? -1 : 0;
                        if (dir != 0 && (dir != s.scrollDir || now - s.lastScroll > 200)) {
                            as[ct][1] = dir;
                            s.lastScroll = now;
                        }
                        s.scrollDir = dir;
                    }
                    default -> {}
                }
            }

            // update press tracking after the outputs used the previous values
            boolean pressDown = b.mode().equals("toggle_button") || b.mode().equals("joystick") ? (h.buttons & 8) != 0 : down;
            s.shortPulse = false;
            if (pressDown && !s.wasDown) {
                s.downSince = now;
                if (b.mode().equals("toggle_button")) s.toggled = !s.toggled;
            } else if (!pressDown && s.wasDown && now - s.downSince <= 600) {
                s.shortPulse = true;
            }
            s.wasDown = pressDown;
        }

        // write into the actions
        for (VRInputAction action : this.inputActions.values()) {
            String actionName = action.name.toLowerCase(Locale.ROOT);
            boolean[] active = digitalActive.get(actionName);
            for (ControllerType type : ControllerType.values()) {
                int i = type.ordinal();
                // unhanded actions are read from index 0 (RIGHT) and combine both hands
                boolean isActive = active != null && (action.isHanded() ? active[i] : active[0] || active[1]);
                if (!action.isHanded() && i != 0) continue;
                long origin = 0;
                if (isActive) {
                    long[] o = origins.get(actionName);
                    origin = action.isHanded() ? o[i] : (o[0] != 0 ? o[0] : o[1]);
                }
                if (action.type.equals("boolean")) {
                    boolean[] st = digitalState.get(actionName);
                    boolean state = st != null && (action.isHanded() ? st[i] : st[0] || st[1]);
                    VRInputAction.DigitalData d = action.digitalData[i];
                    d.isChanged = d.state != state;
                    d.state = state;
                    d.isActive = isActive;
                    d.activeOrigin = origin;
                } else {
                    float[][] st = analogState.get(actionName);
                    float x = 0, y = 0;
                    if (st != null) {
                        if (action.isHanded()) {
                            x = st[i][0];
                            y = st[i][1];
                        } else {
                            x = Math.abs(st[0][0]) > Math.abs(st[1][0]) ? st[0][0] : st[1][0];
                            y = Math.abs(st[0][1]) > Math.abs(st[1][1]) ? st[0][1] : st[1][1];
                        }
                    }
                    VRInputAction.AnalogData a = action.analogData[i];
                    a.deltaX = x - a.x;
                    a.deltaY = y - a.y;
                    a.x = x;
                    a.y = y;
                    a.isActive = isActive;
                    a.activeOrigin = origin;
                }
            }
        }
    }

    @Override
    public void processInputs() {
        if (this.dh.vrSettings.seated || this.dh.viewOnly) {
            this.ignorePressesNextFrame = false;
            return;
        }

        for (VRInputAction action : this.inputActions.values()) {
            if (action.isHanded()) {
                for (ControllerType controllertype : ControllerType.values()) {
                    action.setCurrentHand(controllertype);
                    this.processInputAction(action);
                }
            } else {
                this.processInputAction(action);
            }
        }

        this.processScrollInput(GuiHandler.KEY_SCROLL_AXIS,
            () -> InputSimulator.scrollMouse(0.0D, 1.0D),
            () -> InputSimulator.scrollMouse(0.0D, -1.0D));
        this.processScrollInput(VivecraftVRMod.INSTANCE.keyHotbarScroll,
            () -> this.changeHotbar(-1),
            () -> this.changeHotbar(1));
        this.processSwipeInput(VivecraftVRMod.INSTANCE.keyHotbarSwipeX,
            () -> this.changeHotbar(1),
            () -> this.changeHotbar(-1), null, null);
        this.processSwipeInput(VivecraftVRMod.INSTANCE.keyHotbarSwipeY, null, null,
            () -> this.changeHotbar(-1),
            () -> this.changeHotbar(1));
        this.ignorePressesNextFrame = false;
    }

    // the following is the same logic as MCOpenVR uses

    private void processInputAction(VRInputAction action) {
        if (action.isActive() && action.isEnabledRaw() &&
            (!ClientDataHolderVR.getInstance().vrSettings.ingameBindingsInGui ||
                !(action.actionSet == VRInputActionSet.INGAME &&
                    action.keyBinding.key == InputConstants.Type.MOUSE.getOrCreate(SDLMouse.SDL_BUTTON_LEFT) &&
                    this.mc.gui.screen() != null
                )
            ))
        {
            if (action.isButtonChanged()) {
                if (action.isButtonPressed() && action.isEnabled()) {
                    if (!this.ignorePressesNextFrame || this.canActionBeRepressed(action)) {
                        this.pressAction(action);
                    }
                } else {
                    this.unpressAction(action);
                }
            } else if (action.isButtonPressed() && action.isEnabled() && !action.keyBinding.isDown() &&
                this.canActionBeRepressed(action))
            {
                this.pressAction(action);
            }
        } else if (this.checkIfNotMovement(action)) {
            this.unpressAction(action);
        }
    }

    private boolean canActionBeRepressed(VRInputAction action) {
        return action.actionSet == VRInputActionSet.INGAME &&
            this.unpressedSetKeys.get(action.actionSet).contains(action);
    }

    private void pressAction(VRInputAction action) {
        action.pressBinding();
        this.unpressedSetKeys.get(action.actionSet).remove(action);
    }

    private void unpressAction(VRInputAction action) {
        if (!this.activeActionSets.contains(action.actionSet) && action.isButtonChanged()) {
            this.unpressedSetKeys.get(action.actionSet).add(action);
        }
        action.unpressBinding();
    }

    private boolean checkIfNotMovement(VRInputAction action) {
        return action.keyBinding != this.mc.options.keyLeft &&
            action.keyBinding != this.mc.options.keyRight &&
            action.keyBinding != this.mc.options.keyUp &&
            action.keyBinding != this.mc.options.keyDown || !this.isMovement;
    }

    private void processScrollInput(KeyMapping keyMapping, Runnable upCallback, Runnable downCallback) {
        VRInputAction action = this.getInputAction(keyMapping);
        if (action.isEnabled() && action.getLastOrigin() != 0) {
            float value = action.getAxis2D(false).y();
            if (value > 0.0F) {
                upCallback.run();
            } else if (value < 0.0F) {
                downCallback.run();
            }
        }
    }

    private void processSwipeInput(
        KeyMapping keyMapping, Runnable leftCallback, Runnable rightCallback, Runnable upCallback,
        Runnable downCallback)
    {
        VRInputAction action = this.getInputAction(keyMapping);
        if (action.isEnabled() && action.getLastOrigin() != 0) {
            ControllerType controller = this.findActiveBindingControllerType(keyMapping);
            if (controller != null) {
                TrackpadSwipeSampler sampler = this.trackpadSwipeSamplers.computeIfAbsent(keyMapping.getName(),
                    k -> new TrackpadSwipeSampler());
                sampler.update(controller, action.getAxis2D(false));
                if (sampler.isSwipedUp() && upCallback != null) upCallback.run();
                if (sampler.isSwipedDown() && downCallback != null) downCallback.run();
                if (sampler.isSwipedLeft() && leftCallback != null) leftCallback.run();
                if (sampler.isSwipedRight() && rightCallback != null) rightCallback.run();
            }
        }
    }

    @Override
    protected ControllerType findActiveBindingControllerType(KeyMapping keyMapping) {
        long origin = this.getInputAction(keyMapping).getLastOrigin();
        if (origin == 0) return null;
        boolean right = origin == ORIGIN_RIGHT;
        return right != this.dh.vrSettings.reverseHands ? ControllerType.RIGHT : ControllerType.LEFT;
    }

    @Override
    public List<Long> getOrigins(VRInputAction action) {
        Set<Long> list = new LinkedHashSet<>();
        for (Binding b : this.bindings) {
            if (b.outputs().containsValue(action.name.toLowerCase(Locale.ROOT))) {
                list.add(b.hand() == HAND_LEFT ? ORIGIN_LEFT : ORIGIN_RIGHT);
            }
        }
        return new ArrayList<>(list);
    }

    @Override
    public String getOriginName(long origin) {
        return origin == ORIGIN_LEFT ? "Left Controller" : origin == ORIGIN_RIGHT ? "Right Controller" : "";
    }

    @Override
    public VRRenderer createVRRenderer() {
        return new MacStreamStereoRenderer(this);
    }
}
