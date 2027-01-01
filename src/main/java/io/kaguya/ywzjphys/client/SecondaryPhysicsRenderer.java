package io.kaguya.ywzjphys.client;

import cn.solarmoon.spark_core.physics.api.Quatd;
import cn.solarmoon.spark_core.physics.api.Vec3d;
import cn.solarmoon.spark_core.physics.vehicle.client.VehicleRenderSnapshot;
import com.github.mcmodderanchor.simplebedrockmodel.v2.common.model.runtime.BakedModelInstance;
import com.github.mcmodderanchor.simplebedrockmodel.v2.common.model.runtime.BoneState;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import io.kaguya.ywzjphys.YwzjPhysicRebuildMod;
import io.kaguya.ywzjphys.api.SecondaryPhysicsConfig;
import io.kaguya.ywzjphys.api.SecondaryPhysicsConfig.AttachFrame;
import io.kaguya.ywzjphys.api.SecondaryPhysicsConfig.ClothMeshSpec;
import io.kaguya.ywzjphys.api.SecondaryPhysicsConfig.StowageBodySpec;
import io.kaguya.ywzjphys.api.TrackedPhysicsConfig;
import io.kaguya.ywzjphys.client.SecondaryPhysicsSimulator.ClothMeshAsset;
import io.kaguya.ywzjphys.client.SecondaryPhysicsSimulator.ClothMeshState;
import io.kaguya.ywzjphys.client.SecondaryPhysicsSimulator.ClothQuad;
import io.kaguya.ywzjphys.client.SecondaryPhysicsSimulator.FrameMotion;
import io.kaguya.ywzjphys.client.SecondaryPhysicsSimulator.StowageBodyState;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import io.kaguya.ywzjphys.runtime.TrackedVehicleController;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.entity.vehicle.TrackedVehicle;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 通用外挂行李与伪装网布料 60 Hz 真实物理渲染器：
 * <ul>
 *   <li>对每个声明在 {@code secondary_physics.stowage_bodies} 的子骨骼施加真实 6-DOF 弹簧阻尼弹性位移与摆动旋转；</li>
 *   <li>隐藏声明在 {@code secondary_physics.cloth_meshes} 的静态布料骨骼，在当帧精确骨骼全局变换矩阵下渲染 XPBD 实时形变后的 3D 伪装网；</li>
 *   <li>自动感知车辆加速/急刹/转弯/爬坡倾斜/炮塔与电摇急转/主炮开火冲击波与自然风场，完全零车型硬编码。</li>
 * </ul>
 */
public final class SecondaryPhysicsRenderer {
    public static final SecondaryPhysicsRenderer INSTANCE = new SecondaryPhysicsRenderer();

    private static final class VehicleSecondaryAssets {
        final List<ClothMeshAsset> clothAssets;
        final ResourceLocation defaultTexture;

        VehicleSecondaryAssets(List<ClothMeshAsset> clothAssets, ResourceLocation defaultTexture) {
            this.clothAssets = clothAssets;
            this.defaultTexture = defaultTexture;
        }
    }

    private static final class EntitySecondaryState {
        final List<StowageBodyState> stowageStates = new ArrayList<>();
        final List<ClothMeshState> clothStates = new ArrayList<>();
        final List<Matrix4f> clothGlobalMats = new ArrayList<>();
        final List<Boolean> clothMatValid = new ArrayList<>();

        boolean initialized;
        long lastNanos;
        double accumulatorSec;
        double simTimeSec;

        Vec3d prevVelWorld = Vec3d.Companion.getZERO();
        Quatd prevHullRot = Quatd.Companion.getIDENTITY();
        double prevTurretYaw;
        double prevBarrelPitch;
        double prevCmdYaw;
        double prevCmdPitch;
        double prevTurretYawRate;
        double prevBarrelPitchRate;
        double prevCmdYawRate;
        double prevCmdPitchRate;
        float prevBarrelRecoilM;

        Vec3d filteredAccWorld = Vec3d.Companion.getZERO();
        Vec3d filteredHullAngVel = Vec3d.Companion.getZERO();
        double muzzleBlastEnvelope;
    }

    private final Map<ResourceLocation, VehicleSecondaryAssets> assetCache = new ConcurrentHashMap<>();
    private final Map<Integer, EntitySecondaryState> entityStates = new ConcurrentHashMap<>();

    private SecondaryPhysicsRenderer() {}

    public void clearCache() {
        assetCache.clear();
        entityStates.clear();
    }

    public void removeEntity(int entityId) {
        entityStates.remove(entityId);
    }

    /**
     * 在 {@code VehicleRender.applyAnimationPose} 尾部调用：
     * 1) 推进 60 Hz 固定步长行李与布料真实物理；
     * 2) 将行李弹性位移与摆动旋转直接写入对应 {@link BoneState}；
     * 3) 隐藏静态布料骨骼并锁定当帧精确 {@link Matrix4f} 全局变换供随后的布料 Pass 零错位绘制。
     */
    public void prepareBonesBeforeRender(AbstractVehicle vehicle, BakedModelInstance modelInstance, float partialTick) {
        if (!(vehicle instanceof TrackedVehicle) || modelInstance == null) return;
        TrackedPhysicsConfig config = YwzjPhysicsRegistry.getConfig(vehicle.getVehicleId()).orElse(null);
        if (config == null || !config.isEnabled()) return;
        SecondaryPhysicsConfig sec = config.secondaryPhysics();
        if (!sec.hasActivePhysics()) return;

        // 百车同屏布料预算门控：仅对每帧距相机最近 Top-K（默认 6 辆且 <= 24 m，含本地座驾）运行 60 Hz XPBD 伪装网解算；
        // 超出配额的载具自动保留静态原生伪装网骨骼渲染（完整可见、0 XPBD CPU 开销！）。
        if (!VehicleGpuBatchRenderer.INSTANCE.isClothSimulationAllowedThisFrame(vehicle.getId())) {
            EntitySecondaryState existing = entityStates.get(vehicle.getId());
            if (existing != null) {
                for (int i = 0; i < existing.clothStates.size(); i++) {
                    BoneState bs = modelInstance.getBone(existing.clothStates.get(i).asset.spec.bone());
                    if (bs != null) bs.visible = true;
                    existing.clothMatValid.set(i, Boolean.FALSE);
                }
            } else {
                for (ClothMeshSpec spec : sec.clothMeshes()) {
                    BoneState bs = modelInstance.getBone(spec.bone());
                    if (bs != null) bs.visible = true;
                }
            }
            return;
        }

        VehicleSecondaryAssets assets = assetCache.computeIfAbsent(config.vehicleId(), id -> loadAssets(config));
        EntitySecondaryState ent = entityStates.computeIfAbsent(vehicle.getId(), id -> createEntityState(sec, assets));

        VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(vehicle.getId());
        if (snap != null) {
            ClientTrackedStateStore.ClientTrackEntry entry = ClientTrackedStateStore.INSTANCE.getEntry(vehicle.getId());
            stepEntityPhysics(ent, config, snap, entry);
        }

        // 1. 驱动全部外挂行李/网卷子骨骼的实时 6-DOF 弹簧阻尼位移与摆动角
        for (StowageBodyState st : ent.stowageStates) {
            BoneState bs = modelInstance.getBone(st.spec.bone());
            if (bs == null) continue;
            bs.visible = true;
            // SimpleBedrockModel BoneState x/y/z 单位为模型像素（/16 为米），直接叠加弹性位移
            bs.x += (float) (st.dispX() * 16.0);
            bs.y += (float) (st.dispY() * 16.0);
            bs.z += (float) (st.dispZ() * 16.0);
            bs.rotation.mul(new Quaternionf().rotationXYZ(
                    (float) st.rotXRad(),
                    (float) st.rotYRad(),
                    (float) st.rotZRad()
            ));
        }

        // 2. 隐藏静态布料骨骼并缓存其当帧在车体局部系下的完整精确矩阵（含炮塔转动、主炮俯仰驻退、RWS 回转俯仰！）
        for (int i = 0; i < ent.clothStates.size(); i++) {
            ClothMeshState cs = ent.clothStates.get(i);
            BoneState bs = modelInstance.getBone(cs.asset.spec.bone());
            if (bs != null) {
                bs.visible = false;
                Matrix4f gMat = bs.getGlobalTransform(modelInstance);
                ent.clothGlobalMats.get(i).set(gMat);
                ent.clothMatValid.set(i, Boolean.TRUE);
            } else {
                ent.clothMatValid.set(i, Boolean.FALSE);
            }
        }
    }

    /** 在车体局部 PoseStack 内零 GC 渲染全部 XPBD 实时形变后的 3D 伪装网。 */
    public void renderClothMeshes(
            AbstractVehicle vehicle,
            PoseStack poseStack,
            MultiBufferSource bufferSource,
            int packedLight,
            float partialTick
    ) {
        if (!(vehicle instanceof TrackedVehicle)) return;
        TrackedPhysicsConfig config = YwzjPhysicsRegistry.getConfig(vehicle.getVehicleId()).orElse(null);
        if (config == null || !config.isEnabled() || !config.secondaryPhysics().hasActivePhysics()) return;

        VehicleSecondaryAssets assets = assetCache.get(config.vehicleId());
        EntitySecondaryState ent = entityStates.get(vehicle.getId());
        if (assets == null || ent == null || ent.clothStates.isEmpty()) return;

        int light = vehicle.isDestroyed() ? 64 : packedLight;
        for (int i = 0; i < ent.clothStates.size(); i++) {
            if (!Boolean.TRUE.equals(ent.clothMatValid.get(i))) continue;
            ClothMeshState cs = ent.clothStates.get(i);
            ResourceLocation tex = cs.asset.spec.texture() != null
                    ? cs.asset.spec.texture()
                    : assets.defaultTexture;
            VertexConsumer vc = bufferSource.getBuffer(RenderType.entityCutoutNoCull(tex));

            poseStack.pushPose();
            Matrix4f boneMat = ent.clothGlobalMats.get(i);
            poseStack.last().pose().mul(boneMat);
            poseStack.last().normal().mul(new Matrix3f(boneMat));
            emitDeformedCloth(poseStack, vc, cs, light);
            poseStack.popPose();
        }
    }

    private static void stepEntityPhysics(
            EntitySecondaryState ent,
            TrackedPhysicsConfig config,
            VehicleRenderSnapshot snap,
            ClientTrackedStateStore.ClientTrackEntry entry
    ) {
        long now = System.nanoTime();
        Vec3d velWorld = snap.getLinearVelocity();
        Quatd hullRot = snap.getRotation();
        double turretYaw = snap.getTurretYawRad();
        double barrelPitch = snap.getBarrelPitchRad();
        double cmdYaw = entry != null ? entry.commanderYawRad : 0.0;
        double cmdPitch = entry != null ? entry.commanderPitchRad : 0.0;
        float recoilM = snap.getBarrelRecoilM();

        if (!ent.initialized) {
            ent.initialized = true;
            ent.lastNanos = now;
            ent.prevVelWorld = velWorld;
            ent.prevHullRot = hullRot;
            ent.prevTurretYaw = turretYaw;
            ent.prevBarrelPitch = barrelPitch;
            ent.prevCmdYaw = cmdYaw;
            ent.prevCmdPitch = cmdPitch;
            ent.prevBarrelRecoilM = recoilM;
            return;
        }

        double frameDt = Math.max(0.0, Math.min(0.06, (now - ent.lastNanos) * 1.0e-9));
        ent.lastNanos = now;
        if (frameDt < 1.0e-5) return;

        // 1. 感知主炮开火瞬间（炮管驻退行程突然跃升）：触发炮口超压冲击波包络！
        if (recoilM - ent.prevBarrelRecoilM > 0.035f) {
            ent.muzzleBlastEnvelope = Math.min(1.6, ent.muzzleBlastEnvelope + 1.15);
        }
        ent.prevBarrelRecoilM = recoilM;

        // 2. 低通平滑计算真实世界线加速度、车体角速度及炮塔/电摇角速度与角加速度
        double invDt = 1.0 / Math.max(0.004, frameDt);
        Vec3d rawAcc = velWorld.minus(ent.prevVelWorld).times(invDt);
        double accAlpha = Math.min(1.0, frameDt * 18.0);
        ent.filteredAccWorld = ent.filteredAccWorld.times(1.0 - accAlpha).plus(rawAcc.times(accAlpha));

        Vec3d rawHullAngVel = estimateLocalAngularVelocity(ent.prevHullRot, hullRot, frameDt);
        ent.filteredHullAngVel = ent.filteredHullAngVel.times(1.0 - accAlpha).plus(rawHullAngVel.times(accAlpha));

        double dTurretYaw = TrackedVehicleController.wrapRadSigned(turretYaw - ent.prevTurretYaw);
        double dBarrelPitch = barrelPitch - ent.prevBarrelPitch;
        double dCmdYaw = TrackedVehicleController.wrapRadSigned(cmdYaw - ent.prevCmdYaw);
        double dCmdPitch = cmdPitch - ent.prevCmdPitch;

        double turretYawRate = clamp(dTurretYaw * invDt, -4.5, 4.5);
        double barrelPitchRate = clamp(dBarrelPitch * invDt, -3.0, 3.0);
        double cmdYawRate = clamp(dCmdYaw * invDt, -6.0, 6.0);
        double cmdPitchRate = clamp(dCmdPitch * invDt, -4.5, 4.5);

        double turretYawAcc = clamp((turretYawRate - ent.prevTurretYawRate) * invDt, -25.0, 25.0);
        double barrelPitchAcc = clamp((barrelPitchRate - ent.prevBarrelPitchRate) * invDt, -20.0, 20.0);
        double cmdYawAcc = clamp((cmdYawRate - ent.prevCmdYawRate) * invDt, -30.0, 30.0);
        double cmdPitchAcc = clamp((cmdPitchRate - ent.prevCmdPitchRate) * invDt, -25.0, 25.0);

        ent.prevVelWorld = velWorld;
        ent.prevHullRot = hullRot;
        ent.prevTurretYaw = turretYaw;
        ent.prevBarrelPitch = barrelPitch;
        ent.prevCmdYaw = cmdYaw;
        ent.prevCmdPitch = cmdPitch;
        ent.prevTurretYawRate = turretYawRate;
        ent.prevBarrelPitchRate = barrelPitchRate;
        ent.prevCmdYawRate = cmdYawRate;
        ent.prevCmdPitchRate = cmdPitchRate;

        // 3. 严格 60 Hz 固定子步推进（帧率无关，至多追赶 4 步）
        ent.accumulatorSec = Math.min(0.07, ent.accumulatorSec + frameDt);
        int substeps = 0;
        Vec3d muzzleLocal = TrackedVehicleController.toMcLocal(config.turret().barrelPivot())
                .plus(TrackedVehicleController.toMcLocal(config.turret().muzzleOffset()));

        while (ent.accumulatorSec >= SecondaryPhysicsSimulator.FIXED_DT && substeps < 4) {
            double dt = SecondaryPhysicsSimulator.FIXED_DT;
            ent.accumulatorSec -= dt;
            ent.simTimeSec += dt;
            substeps++;

            // 炮口冲击波呈真实指数衰减（约 0.18 s 猛烈吹掀再迅速卸压）
            double blastNow = ent.muzzleBlastEnvelope;
            ent.muzzleBlastEnvelope *= Math.exp(-8.5 * dt);
            if (ent.muzzleBlastEnvelope < 1.0e-3) ent.muzzleBlastEnvelope = 0.0;

            // 自然空间变化环境微风（轻柔缓慢转向，让静止时伪装网边缘有生命感）
            double wt = ent.simTimeSec;
            Vec3d ambientWind = new Vec3d(
                    1.15 * Math.sin(wt * 0.37) + 0.55 * Math.cos(wt * 0.91),
                    0.12 * Math.sin(wt * 0.63),
                    1.15 * Math.cos(wt * 0.31) + 0.45 * Math.sin(wt * 0.77)
            );

            EnumMap<AttachFrame, FrameMotion> motions = new EnumMap<>(AttachFrame.class);
            for (AttachFrame f : AttachFrame.values()) {
                Quatd fRot = SecondaryPhysicsSimulator.resolveFrameWorldRot(
                        f, hullRot, turretYaw, barrelPitch, cmdYaw, cmdPitch);
                Vec3d fAngVel = switch (f) {
                    case HULL -> ent.filteredHullAngVel;
                    case TURRET -> ent.filteredHullAngVel.plus(new Vec3d(0.0, turretYawRate, 0.0));
                    case BARREL -> ent.filteredHullAngVel.plus(new Vec3d(barrelPitchRate, turretYawRate, 0.0));
                    case COMMANDER_YAW -> ent.filteredHullAngVel.plus(new Vec3d(0.0, turretYawRate + cmdYawRate, 0.0));
                    case COMMANDER_PITCH -> ent.filteredHullAngVel.plus(new Vec3d(cmdPitchRate, turretYawRate + cmdYawRate, 0.0));
                };
                Vec3d fAngAcc = switch (f) {
                    case HULL -> Vec3d.Companion.getZERO();
                    case TURRET -> new Vec3d(0.0, turretYawAcc, 0.0);
                    case BARREL -> new Vec3d(barrelPitchAcc, turretYawAcc, 0.0);
                    case COMMANDER_YAW -> new Vec3d(0.0, turretYawAcc + cmdYawAcc, 0.0);
                    case COMMANDER_PITCH -> new Vec3d(cmdPitchAcc, turretYawAcc + cmdYawAcc, 0.0);
                };
                motions.put(f, new FrameMotion(
                        fRot, velWorld, ent.filteredAccWorld,
                        fAngVel, fAngAcc, ambientWind,
                        blastNow, muzzleLocal, new Vec3d(0.0, 0.0, -1.0),
                        ent.simTimeSec
                ));
            }

            for (StowageBodyState st : ent.stowageStates) {
                st.step(dt, motions.get(st.spec.attachFrame()));
            }
            for (ClothMeshState cs : ent.clothStates) {
                cs.step(dt, motions.get(cs.asset.spec.attachFrame()));
            }
        }
    }

    private static EntitySecondaryState createEntityState(SecondaryPhysicsConfig sec, VehicleSecondaryAssets assets) {
        EntitySecondaryState ent = new EntitySecondaryState();
        for (StowageBodySpec spec : sec.stowageBodies()) {
            ent.stowageStates.add(new StowageBodyState(spec));
        }
        for (ClothMeshAsset ca : assets.clothAssets) {
            ent.clothStates.add(new ClothMeshState(ca));
            ent.clothGlobalMats.add(new Matrix4f());
            ent.clothMatValid.add(Boolean.FALSE);
        }
        return ent;
    }

    private static VehicleSecondaryAssets loadAssets(TrackedPhysicsConfig config) {
        ResourceLocation defaultTex = new ResourceLocation(
                config.vehicleId().getNamespace(),
                "textures/entity/" + config.vehicleId().getPath() + ".png"
        );
        SecondaryPhysicsConfig sec = config.secondaryPhysics();
        if (sec.clothMeshes().isEmpty()) {
            return new VehicleSecondaryAssets(List.of(), defaultTex);
        }
        JsonObject modelJson = loadModelJson(config.trackBelt().modelResource());
        List<ClothMeshAsset> built = new ArrayList<>();
        if (modelJson != null) {
            for (ClothMeshSpec spec : sec.clothMeshes()) {
                ClothMeshAsset asset = ClothMeshAsset.buildFromModelJson(modelJson, spec);
                if (asset != null) {
                    built.add(asset);
                    YwzjPhysicRebuildMod.LOGGER.info(
                            "[SecondaryPhysics] Built cloth mesh '{}' for {}: {} verts, {} quads, {} patches, {} pins",
                            spec.bone(), config.vehicleId(), asset.vertexCount, asset.quads.size(),
                            asset.patchCount, asset.pinnedCount
                    );
                }
            }
        }
        return new VehicleSecondaryAssets(List.copyOf(built), defaultTex);
    }

    private static JsonObject loadModelJson(ResourceLocation modelRes) {
        if (modelRes == null) return null;
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.getResourceManager() == null) return null;
            Optional<Resource> res = mc.getResourceManager().getResource(modelRes);
            if (res.isEmpty()) return null;
            try (InputStream is = res.get().open();
                 InputStreamReader r = new InputStreamReader(is, StandardCharsets.UTF_8)) {
                return JsonParser.parseReader(r).getAsJsonObject();
            }
        } catch (Throwable t) {
            YwzjPhysicRebuildMod.LOGGER.warn("[SecondaryPhysics] Failed to load model JSON {}", modelRes, t);
            return null;
        }
    }

    private static void emitDeformedCloth(
            PoseStack poseStack,
            VertexConsumer vc,
            ClothMeshState state,
            int light
    ) {
        Matrix4f mat = poseStack.last().pose();
        Matrix3f nmat = poseStack.last().normal();
        float[] px = state.posX, py = state.posY, pz = state.posZ;
        float[] rnx = state.asset.restNx, rny = state.asset.restNy, rnz = state.asset.restNz;

        for (ClothQuad q : state.asset.quads) {
            int i0 = q.v0(), i1 = q.v1(), i2 = q.v2(), i3 = q.v3();
            float x0 = px[i0], y0 = py[i0], z0 = pz[i0];
            float x1 = px[i1], y1 = py[i1], z1 = pz[i1];
            float x2 = px[i2], y2 = py[i2], z2 = pz[i2];
            float x3 = px[i3], y3 = py[i3], z3 = pz[i3];

            // 按变形后的真实四边面重算单位法线（与原始法线点积对齐方向，保证双面与光照完全自然！）
            float d1x = x1 - x3, d1y = y1 - y3, d1z = z1 - z3;
            float d2x = x2 - x0, d2y = y2 - y0, d2z = z2 - z0;
            float fnx = d1y * d2z - d1z * d2y;
            float fny = d1z * d2x - d1x * d2z;
            float fnz = d1x * d2y - d1y * d2x;
            float len = (float) Math.sqrt(fnx * fnx + fny * fny + fnz * fnz);
            if (len > 1.0e-6f) {
                fnx /= len;
                fny /= len;
                fnz /= len;
                if (fnx * rnx[i0] + fny * rny[i0] + fnz * rnz[i0] < 0.0f) {
                    fnx = -fnx;
                    fny = -fny;
                    fnz = -fnz;
                }
            } else {
                fnx = rnx[i0];
                fny = rny[i0];
                fnz = rnz[i0];
            }

            vc.vertex(mat, x0, y0, z0).color(255, 255, 255, 255).uv(q.u0(), q.v0Tex()).overlayCoords(OverlayTexture.NO_OVERLAY).uv2(light).normal(nmat, fnx, fny, fnz).endVertex();
            vc.vertex(mat, x1, y1, z1).color(255, 255, 255, 255).uv(q.u1(), q.v1Tex()).overlayCoords(OverlayTexture.NO_OVERLAY).uv2(light).normal(nmat, fnx, fny, fnz).endVertex();
            vc.vertex(mat, x2, y2, z2).color(255, 255, 255, 255).uv(q.u2(), q.v2Tex()).overlayCoords(OverlayTexture.NO_OVERLAY).uv2(light).normal(nmat, fnx, fny, fnz).endVertex();
            vc.vertex(mat, x3, y3, z3).color(255, 255, 255, 255).uv(q.u3(), q.v3Tex()).overlayCoords(OverlayTexture.NO_OVERLAY).uv2(light).normal(nmat, fnx, fny, fnz).endVertex();
        }
    }

    private static Vec3d estimateLocalAngularVelocity(Quatd prev, Quatd curr, double dt) {
        Quatd dq = SecondaryPhysicsSimulator.mulQuat(SecondaryPhysicsSimulator.inverseQuat(prev), curr);
        double w = dq.getW();
        double sign = w < 0.0 ? -1.0 : 1.0;
        double vx = dq.getX() * sign, vy = dq.getY() * sign, vz = dq.getZ() * sign;
        double sinHalf = Math.sqrt(vx * vx + vy * vy + vz * vz);
        if (sinHalf < 1.0e-7) return Vec3d.Companion.getZERO();
        double angle = 2.0 * Math.atan2(sinHalf, Math.abs(w));
        double scale = Math.min(8.0, angle / Math.max(0.004, dt)) / sinHalf;
        return new Vec3d(vx * scale, vy * scale, vz * scale);
    }

    private static double clamp(double v, double lo, double hi) {
        return Double.isFinite(v) ? Math.max(lo, Math.min(hi, v)) : 0.0;
    }
}
