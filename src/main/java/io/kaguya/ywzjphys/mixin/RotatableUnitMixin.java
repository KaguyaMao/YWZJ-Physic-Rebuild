package io.kaguya.ywzjphys.mixin;

import cn.solarmoon.spark_core.physics.vehicle.client.VehicleRenderSnapshot;
import io.kaguya.ywzjphys.client.ClientTrackedStateStore;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import io.kaguya.ywzjphys.runtime.ServerPhysicsWorldManager;
import io.kaguya.ywzjphys.runtime.TrackedVehicleController;
import net.minecraft.util.Mth;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.vehicle.LocalVehiclePlayer;
import org.ywzj.vehicle.vehicle.part.PartUnit;
import org.ywzj.vehicle.vehicle.part.RotatableUnit;

/**
 * 受管履带载具主炮塔物理稳像协同与 Squad 炮塔环战损速率调节：
 * <ol>
 *   <li>按 Squad 炮塔环模块血量动态调节转向/俯仰速率（>70%: 100%，35~70%: 75%，1~35%: 45%，0%: 15%）；</li>
 *   <li>服务端主炮塔（{@code turret}）由 {@link TrackedVehicleController} 60 Hz 真物理双轴稳定器权威驱动，
 *       取消原生 20 Hz {@code tickRot} 抢控覆盖；</li>
 *   <li>客户端非本地炮手直接消费 60 Hz 物理稳像同步角（144 FPS 平滑插值）；本地炮手在稳定器开启时跟随实时世界稳像，
 *       关闭稳定器时解除世界补偿使炮管与炮镜随车体颠簸真实摇晃。</li>
 * </ol>
 */
@Mixin(value = RotatableUnit.class, remap = false)
public abstract class RotatableUnitMixin {

    @Shadow public float xRotSpeed;
    @Shadow public float yRotSpeed;
    @Shadow protected float xRot;
    @Shadow protected float yRot;
    @Shadow public float xRotO;
    @Shadow public float yRotO;
    @Shadow protected float xAimRot;
    @Shadow protected float yAimRot;
    @Shadow public float xRotMin;
    @Shadow public float xRotMax;

    @Unique private boolean ywzjphys$baseSpeedCaptured = false;
    @Unique private float ywzjphys$baseXRotSpeed = 0f;
    @Unique private float ywzjphys$baseYRotSpeed = 0f;

    @Inject(method = "tickRot", at = @At("HEAD"), cancellable = true)
    private void ywzjphys$applyPhysicsStabilizerAndDamageScale(CallbackInfo ci) {
        PartUnit<?> selfPart = (PartUnit<?>) (Object) this;
        AbstractVehicle vehicle = selfPart.getVehicle();
        if (vehicle == null || !YwzjPhysicsRegistry.isManaged(vehicle)) {
            return;
        }
        if (!"turret".equals(selfPart.getId())) {
            return;
        }
        if (!ywzjphys$baseSpeedCaptured) {
            ywzjphys$baseXRotSpeed = this.xRotSpeed;
            ywzjphys$baseYRotSpeed = this.yRotSpeed;
            ywzjphys$baseSpeedCaptured = true;
        }

        if (!vehicle.level().isClientSide()) {
            TrackedVehicleController ctrl = ServerPhysicsWorldManager.INSTANCE.getController(vehicle);
            if (ctrl != null) {
                double scale = ctrl.moduleHealth().getTurretTraverseScale();
                this.xRotSpeed = (float) (ywzjphys$baseXRotSpeed * scale);
                this.yRotSpeed = (float) (ywzjphys$baseYRotSpeed * scale);
                // 服务端受管主炮塔由 60 Hz Rapier 真物理双轴稳定器权威推进，防止 20 Hz 原生 tickRot 抢控覆盖
                this.xRotO = this.xRot;
                this.yRotO = this.yRot;
                ci.cancel();
            }
            return;
        }

        // 客户端路径
        ClientTrackedStateStore.ClientTrackEntry entry = ClientTrackedStateStore.INSTANCE.getEntry(vehicle.getId());
        double scale = 1.0;
        if (entry != null) {
            if (entry.isTurretDisabled() || entry.turretPct <= 0) {
                scale = 0.15;
            } else if (entry.turretPct <= 35) {
                scale = 0.45;
            } else if (entry.turretPct <= 70) {
                scale = 0.75;
            }
        }
        this.xRotSpeed = (float) (ywzjphys$baseXRotSpeed * scale);
        this.yRotSpeed = (float) (ywzjphys$baseYRotSpeed * scale);

        boolean isLocalGunner = selfPart.getOwner() != null
                && selfPart.getOwner() == LocalVehiclePlayer.instance.getPlayer();
        if (entry == null) {
            return;
        }

        if (!isLocalGunner) {
            // 旁观者 / 车长 / 驾驶员视角：直接消费服务端 60 Hz 真物理稳定器求解角，144 FPS 丝滑观瞄无抖动
            VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(vehicle.getId());
            float physYawRad = snap != null ? snap.getTurretYawRad() : entry.turretYawRad;
            float physPitchRad = snap != null ? snap.getBarrelPitchRad() : entry.barrelPitchRad;
            this.xRotO = this.xRot;
            this.yRotO = this.yRot;
            this.yRot = Mth.wrapDegrees((float) -Math.toDegrees(physYawRad));
            this.xRot = Mth.clamp((float) Math.toDegrees(physPitchRad), this.xRotMin, this.xRotMax);
            ci.cancel();
        } else if (entry.isStabilizerOn() && !entry.isTurretDisabled() && vehicle.hasPower()) {
            // 本地炮手且物理稳定器开启：结合服务端权威物理稳像与实时瞄准目标做高响应防抖跟进
            VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(vehicle.getId());
            if (snap != null) {
                float physYDeg = Mth.wrapDegrees((float) -Math.toDegrees(snap.getTurretYawRad()));
                float physXDeg = Mth.clamp((float) Math.toDegrees(snap.getBarrelPitchRad()), this.xRotMin, this.xRotMax);
                // 若玩家当前正在拉枪（xAimRot/yAimRot 偏离当前炮管较大），允许客户端按本地速率平滑预判；
                // 若正在稳像瞄准同一目标（差值小），直接柔和贴合服务端物理稳像角以消除任何 20Hz 漂移！
                float aimErrY = Math.abs(Mth.degreesDifference(this.yRot, this.yAimRot));
                float aimErrX = Math.abs(this.xAimRot - this.xRot);
                if (aimErrY < 3.5f && aimErrX < 3.5f) {
                    this.xRotO = this.xRot;
                    this.yRotO = this.yRot;
                    float blendY = Mth.degreesDifference(this.yRot, physYDeg);
                    this.yRot = Mth.wrapDegrees(this.yRot + Mth.clamp(blendY, -this.yRotSpeed * 2.2f, this.yRotSpeed * 2.2f));
                    float blendX = physXDeg - this.xRot;
                    this.xRot = Mth.clamp(this.xRot + Mth.clamp(blendX, -this.xRotSpeed * 2.2f, this.xRotSpeed * 2.2f), this.xRotMin, this.xRotMax);
                    ci.cancel();
                }
            }
        }
        // 本地炮手且稳定器关闭（MANUAL）：放行原生局部角度步进，同时 WeaponUnitMixin 屏蔽原生 <5° 伪稳像，
        // 于是车身颠簸时炮管和炮镜会随车体真实起伏摇晃！
    }
}
