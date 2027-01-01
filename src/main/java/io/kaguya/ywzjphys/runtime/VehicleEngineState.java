package io.kaguya.ywzjphys.runtime;

/**
 * Squad 风格载具引擎状态机（纯状态机，60 Hz 子步驱动，支持脱离 Minecraft 服务端独立单元测试）。
 *
 * 状态流转：
 * - {@code OFF(0)} --(玩家开启引擎且有油且引擎模块未瘫痪)--> {@code STARTING(1)}（1.85 s 启动延迟并播 Squad 启动音）
 * - {@code STARTING(1)} --(启动完成)--> {@code RUNNING(2)}（允许输出驱动力，播怠速/运行音）
 * - {@code RUNNING(2)} --(玩家熄火 / 断油)--> {@code STOPPING(3)}（0.70 s 停机过渡，立刻切断驱动力并播停机音）
 * - {@code STOPPING(3)} --(停机完成)--> {@code OFF(0)}
 * - 任意状态 --(引擎模块血量归零 / 载具摧毁)--> {@code DISABLED(4)}（强制切断动力，修复恢复后回落到 {@code OFF} 待玩家点火）
 */
public final class VehicleEngineState {
    public static final byte STATE_OFF = 0;
    public static final byte STATE_STARTING = 1;
    public static final byte STATE_RUNNING = 2;
    public static final byte STATE_STOPPING = 3;
    public static final byte STATE_DISABLED = 4;

    public static final double START_DURATION_S = 1.85;
    public static final double STOP_DURATION_S = 0.70;

    public enum SoundCue {
        NONE,
        ENGINE_START,
        ENGINE_STOP
    }

    private byte state;
    private double phaseTimerS = 0.0;
    private boolean userCommandedOn;
    private double rpmNormalized = 0.0;

    public VehicleEngineState(boolean initiallyRunning) {
        this.userCommandedOn = initiallyRunning;
        this.state = initiallyRunning ? STATE_RUNNING : STATE_OFF;
        this.rpmNormalized = initiallyRunning ? 0.25 : 0.0;
    }

    public byte getState() {
        return state;
    }

    public boolean isRunning() {
        return state == STATE_RUNNING;
    }

    public boolean isStarting() {
        return state == STATE_STARTING;
    }

    public boolean isOff() {
        return state == STATE_OFF;
    }

    public boolean isDisabled() {
        return state == STATE_DISABLED;
    }

    public boolean isUserCommandedOn() {
        return userCommandedOn;
    }

    public float getStartProgress() {
        if (state == STATE_RUNNING) return 1.0f;
        if (state == STATE_STARTING) {
            return (float) Math.max(0.0, Math.min(1.0, phaseTimerS / START_DURATION_S));
        }
        if (state == STATE_STOPPING) {
            return (float) Math.max(0.0, Math.min(1.0, 1.0 - phaseTimerS / STOP_DURATION_S));
        }
        return 0.0f;
    }

    public float getRpmNormalized() {
        return (float) rpmNormalized;
    }

    /** 玩家手动切换引擎开关（键盘引擎键或手柄 D-Pad ↓）。 */
    public void requestToggle() {
        if (state == STATE_RUNNING || state == STATE_STARTING) {
            userCommandedOn = false;
        } else {
            userCommandedOn = true;
        }
    }

    /** 显式设定玩家期望引擎状态（用于与 YWZJ 原生 toggleEngine 事件对齐）。 */
    public void setUserCommandedOn(boolean on) {
        this.userCommandedOn = on;
    }

    /**
     * 推进一个 60 Hz 物理子步，返回本子步需要触发的一次性 Squad 引擎音效提示。
     */
    public SoundCue step(
            double dt,
            boolean hasFuel,
            boolean engineModuleDisabled,
            boolean vehicleDestroyed,
            double throttleAbs,
            double speedRatio
    ) {
        if (!Double.isFinite(dt) || dt <= 0.0) {
            return SoundCue.NONE;
        }
        if (vehicleDestroyed || engineModuleDisabled) {
            SoundCue cue = (state == STATE_RUNNING || state == STATE_STARTING) ? SoundCue.ENGINE_STOP : SoundCue.NONE;
            state = STATE_DISABLED;
            phaseTimerS = 0.0;
            userCommandedOn = false;
            rpmNormalized = Math.max(0.0, rpmNormalized - dt * 1.4);
            return cue;
        }
        if (state == STATE_DISABLED) {
            // 引擎模块已被修好，恢复至 OFF 等待玩家手动重启
            state = STATE_OFF;
            phaseTimerS = 0.0;
        }

        boolean canRun = userCommandedOn && hasFuel;
        SoundCue cue = SoundCue.NONE;

        switch (state) {
            case STATE_OFF -> {
                if (canRun) {
                    state = STATE_STARTING;
                    phaseTimerS = 0.0;
                    cue = SoundCue.ENGINE_START;
                }
            }
            case STATE_STARTING -> {
                if (!canRun) {
                    state = STATE_STOPPING;
                    phaseTimerS = 0.0;
                    cue = SoundCue.ENGINE_STOP;
                } else {
                    phaseTimerS += dt;
                    if (phaseTimerS >= START_DURATION_S) {
                        state = STATE_RUNNING;
                        phaseTimerS = 0.0;
                    }
                }
            }
            case STATE_RUNNING -> {
                if (!canRun) {
                    state = STATE_STOPPING;
                    phaseTimerS = 0.0;
                    cue = SoundCue.ENGINE_STOP;
                }
            }
            case STATE_STOPPING -> {
                phaseTimerS += dt;
                if (canRun && phaseTimerS >= 0.20) {
                    state = STATE_STARTING;
                    phaseTimerS = 0.0;
                    cue = SoundCue.ENGINE_START;
                } else if (phaseTimerS >= STOP_DURATION_S) {
                    state = STATE_OFF;
                    phaseTimerS = 0.0;
                }
            }
            default -> state = STATE_OFF;
        }

        double targetRpm = switch (state) {
            case STATE_RUNNING -> Math.min(1.0, 0.24 + 0.42 * Math.min(1.0, Math.abs(throttleAbs)) + 0.34 * Math.min(1.0, Math.abs(speedRatio)));
            case STATE_STARTING -> 0.12 + 0.26 * getStartProgress();
            case STATE_STOPPING -> 0.22 * getStartProgress();
            default -> 0.0;
        };
        double rate = targetRpm > rpmNormalized ? 2.4 : 1.8;
        rpmNormalized += (targetRpm - rpmNormalized) * Math.min(1.0, dt * rate);
        if (rpmNormalized < 1.0e-4) rpmNormalized = 0.0;
        return cue;
    }
}
