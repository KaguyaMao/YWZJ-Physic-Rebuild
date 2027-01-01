package io.kaguya.ywzjphys.client;

import cn.solarmoon.spark_core.physics.vehicle.client.SpatialGain;
import io.kaguya.ywzjphys.runtime.VehicleEngineState;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.vehicle.LocalVehiclePlayer;

/**
 * 履带载具空间音频调制器：依据观察者距离、车内外状态、Squad 引擎状态机阶段、发动机转速与履带线速度输出平滑音量与音高。
 */
public final class TrackedSpatialAudioController {
    private TrackedSpatialAudioController() {}

    public record AudioModulation(float engineVolume, float enginePitch, float trackVolume) {}

    public static final AudioModulation SILENT = new AudioModulation(0.0f, 0.5f, 0.0f);
    private static final double AUDIO_CULL_DIST_SQ = 64.0 * 64.0;

    public static AudioModulation compute(AbstractVehicle vehicle, double beltSpeedMps, double rpmNormalized, double load, boolean turbineStyle) {
        return compute(vehicle, beltSpeedMps, rpmNormalized, load, turbineStyle, VehicleEngineState.STATE_RUNNING, 1.0f);
    }

    public static AudioModulation compute(
            AbstractVehicle vehicle,
            double beltSpeedMps,
            double rpmNormalized,
            double load,
            boolean turbineStyle,
            byte engineState,
            float engineStartProgress
    ) {
        boolean engineOff = (engineState == VehicleEngineState.STATE_OFF || engineState == VehicleEngineState.STATE_DISABLED);
        if (engineOff && Math.abs(beltSpeedMps) < 0.05) {
            return SILENT;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return new AudioModulation(1.0f, 1.0f, 0.0f);
        }
        Vec3 camPos = mc.gameRenderer.getMainCamera().getPosition();
        double dx = camPos.x - vehicle.getX();
        double dy = camPos.y - vehicle.getY();
        double dz = camPos.z - vehicle.getZ();
        double distSq = dx * dx + dy * dy + dz * dz;
        boolean riding = mc.player.getVehicle() == vehicle;
        if (!riding && distSq > AUDIO_CULL_DIST_SQ) {
            return SILENT;
        }
        double dist = Math.sqrt(distSq);
        var view = LocalVehiclePlayer.instance;
        boolean sideCam = TracksideCameraController.INSTANCE.isActiveFor(vehicle);
        boolean insideCabin = riding
                && !sideCam
                && (view.vehicle == vehicle
                    ? view.viewType != LocalVehiclePlayer.ViewType.THIRD_PERSON
                    : mc.options.getCameraType().isFirstPerson());

        float trackVol = SpatialGain.INSTANCE.computeTrackVolume(beltSpeedMps, dist, 48.0);
        if (engineOff) {
            return trackVol <= 1.0e-4f ? SILENT : new AudioModulation(0.0f, 0.5f, trackVol);
        }
        float baseVol = SpatialGain.INSTANCE.computeEngineVolume(dist, 64.0, insideCabin, load);
        float stateGain = switch (engineState) {
            case VehicleEngineState.STATE_STARTING -> Math.max(0.15f, Math.min(1.0f, engineStartProgress));
            case VehicleEngineState.STATE_STOPPING -> Math.max(0.0f, Math.min(1.0f, engineStartProgress));
            default -> 1.0f;
        };
        float pitch = SpatialGain.INSTANCE.computeEnginePitch(rpmNormalized, turbineStyle);
        return new AudioModulation(baseVol * stateGain, pitch, trackVol);
    }
}
