package io.kaguya.ywzjphys.client;

import org.ywzj.vehicle.vehicle.control.ControlUnit;

/**
 * 单个客户端 tick 的物理手柄输入快照（在 YWZJ 发送移动控制包前采集）。
 */
public record TrackedPadFrame(
        float x,
        float y,
        boolean scope,
        boolean fire,
        boolean secondaryFire,
        boolean handbrake,
        boolean brake,
        boolean drive,
        boolean leave,
        boolean smoke,
        boolean freelook,
        boolean previous,
        boolean next,
        boolean switchAmmo,
        boolean zoom,
        boolean thermal,
        boolean switchView,
        boolean toggleEngine,
        boolean changeSeat,
        boolean openInventory
) {
    public static final TrackedPadFrame IDLE = new TrackedPadFrame(
            0f, 0f,
            false, false, false,
            false, false, false, false,
            false, false, false, false,
            false, false, false, false,
            false, false, false
    );

    public static final float STICK_DEADZONE = 0.20f;
    public static final float TRIGGER_THRESHOLD = 0.35f;

    public boolean moving() {
        return Math.abs(x) > STICK_DEADZONE
                || Math.abs(y) > STICK_DEADZONE
                || drive
                || handbrake
                || brake;
    }

    public void merge(ControlUnit control) {
        // 与键盘相反方向在服务端叠加逻辑中相互抵消；推倒车时屏蔽定速前进防止抢轴
        control.left |= x < -STICK_DEADZONE;
        control.right |= x > STICK_DEADZONE;
        control.backward |= y > STICK_DEADZONE;
        control.forward |= y < -STICK_DEADZONE || (drive && !control.backward);
        control.down |= handbrake || brake;
    }

    /** 仅在单个肩键新按下（上升沿）时返回 -1/+1，按住或双键同按时返回 0。 */
    public int weaponStep(TrackedPadFrame last) {
        if (previous == next) return 0;
        if (previous && !last.previous) return -1;
        return next && !last.next ? 1 : 0;
    }

    public boolean justPressedLeave(TrackedPadFrame last) { return leave && !last.leave; }
    public boolean justPressedHandbrake(TrackedPadFrame last) { return handbrake && !last.handbrake; }
    public boolean justPressedSmoke(TrackedPadFrame last) { return smoke && !last.smoke; }
    public boolean justPressedSwitchAmmo(TrackedPadFrame last) { return switchAmmo && !last.switchAmmo; }
    public boolean justPressedZoom(TrackedPadFrame last) { return zoom && !last.zoom; }
    public boolean justPressedThermal(TrackedPadFrame last) { return thermal && !last.thermal; }
    public boolean justPressedSwitchView(TrackedPadFrame last) { return switchView && !last.switchView; }
    public boolean justPressedToggleEngine(TrackedPadFrame last) { return toggleEngine && !last.toggleEngine; }
    public boolean justPressedChangeSeat(TrackedPadFrame last) { return changeSeat && !last.changeSeat; }
    public boolean justPressedOpenInventory(TrackedPadFrame last) { return openInventory && !last.openInventory; }
}
