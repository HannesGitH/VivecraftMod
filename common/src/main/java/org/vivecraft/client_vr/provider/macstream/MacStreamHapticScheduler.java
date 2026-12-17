package org.vivecraft.client_vr.provider.macstream;

import org.vivecraft.client_vr.provider.ControllerType;
import org.vivecraft.client_vr.provider.HapticScheduler;

import java.util.concurrent.TimeUnit;

public class MacStreamHapticScheduler extends HapticScheduler {
    private final MacStreamVR vr;

    public MacStreamHapticScheduler(MacStreamVR vr) {
        this.vr = vr;
    }

    @Override
    public void queueHapticPulse(
        ControllerType controller, float durationSeconds, float frequency, float amplitude, float delaySeconds)
    {
        // protocol: 0 = left, 1 = right
        int hand = controller == ControllerType.RIGHT ? 1 : 0;
        this.executor.schedule(() -> {
            if (this.vr.nat != null) {
                this.vr.nat.haptic(hand, durationSeconds, frequency, amplitude);
            }
        }, (long) (delaySeconds * 1000000.0F), TimeUnit.MICROSECONDS);
    }
}
