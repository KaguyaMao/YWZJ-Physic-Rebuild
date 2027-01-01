package io.kaguya.ywzjphys.client.vfx;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import io.kaguya.ywzjphys.YwzjPhysicRebuildMod;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 单 DrawCall 首尾无缝纯压暗动态贴地履带印渲染器（零彩色贴纸纹理、零重叠变黑杠、零 GC 环形缓冲池）。
 *
 * <p>核心实现原则：
 * <ul>
 *   <li><b>纯压暗地面原纹理</b>：贴图 {@code track_rut_pixel.png} 全像素 RGB 恒为 {@code (0, 0, 0)}，
 *       顶点色恒为 {@code (0, 0, 0, darkenAlpha * fade)}，仅靠 Alpha 通道中精确刻画的履带板硬边像素花纹
 *       执行 {@code Out = (1 - maskAlpha * darkenAlpha) * GroundTex}，100% 保留草地/泥土/沙地/积雪/Esterrin
 *       原方块纹理细节，仅仅按真实履带样式将经过处自然变暗；</li>
 *   <li><b>首尾无缝连续丝带拼接</b>：每侧履带保存上一节前沿贴地双顶点，新推进 {@code >= 0.45 m} 或偏航
 *       {@code >= 8°} 时直接首尾相连成连续 Quad（0 重叠杜绝接缝二次压暗、0 缝隙），且永远以实际位移方向
 *       定义绕序，前进/倒车/原地中心转向均严格法线朝上不被背面剔除；</li>
 *   <li><b>单次 DrawCall + 百车百帧</b>：定长 {@value #MAX_SEGMENTS} 段原始数组环形池，在
 *       {@code AFTER_SOLID_BLOCKS} 阶段 1 次 {@code getBuffer + endBatch} 绘制全图（64 m + 视锥剔除 + 末尾 25% 淡出）。</li>
 * </ul>
 */
/**
 * 保留纯数学环形缓冲池供历史测试兼容；实际游戏运行时已全面切换为使用 YWZJ 原生自带履带印（{@code ParticleUtil.spawnTracks}），
 * 本类不再订阅 Forge 渲染总线、不再绘制自定义履带印。
 */
public final class TrackMarkGroundRenderer {
    public static final ResourceLocation TRACK_DARKEN_MASK_ATLAS =
            new ResourceLocation(YwzjPhysicRebuildMod.MOD_ID, "textures/vfx/track_rut_pixel.png");

    /** 履带板压暗花纹样式（对应 2×2 纯黑 Alpha 遮罩图集的 4 个象限，无任何地形色彩）。 */
    public static final byte STYLE_WESTERN_DUAL_PAD = 0; // 西式双排挂胶块履带 (M1 / Leopard 2 / Challenger 2)
    public static final byte STYLE_EASTERN_GROUSER = 1;  // 俄系/中系单销通长防滑齿筋履带 (T-72 / T-90 / T-64 / ZTZ-99A)
    public static final byte STYLE_ROAD_SKID = 2;        // 硬质公路滑移/急刹双道橡胶擦痕
    public static final byte STYLE_HEAVY_DUAL = 3;       // 重型通用交错双齿

    public static final int MAX_SEGMENTS = 1600;
    public static final float SURFACE_LIFT_M = 0.028f;
    public static final double MIN_STEP_DIST_M = 0.45;
    public static final double MIN_STEP_DIST_SQ = MIN_STEP_DIST_M * MIN_STEP_DIST_M;
    public static final double MIN_YAW_STEP_RAD = Math.toRadians(8.0);
    public static final double MAX_CHAIN_LINK_DIST_SQ = 2.6 * 2.6;
    public static final double RENDER_DIST_SQ = 64.0 * 64.0;
    private static final float UV_PAD = 0.004f;

    /** 每辆受管载具的左右履带无缝丝带链追踪状态。 */
    public static final class VehicleTrackStampState {
        public boolean hasLeft = false;
        public double lastLx, lastLy, lastLz;
        public double lastLeftYawRad;
        public boolean hasLeftChainEdge = false;
        public float leftPrevLx, leftPrevLy, leftPrevLz;
        public float leftPrevRx, leftPrevRy, leftPrevRz;
        public byte leftChainStyle = -1;

        public boolean hasRight = false;
        public double lastRx, lastRy, lastRz;
        public double lastRightYawRad;
        public boolean hasRightChainEdge = false;
        public float rightPrevLx, rightPrevLy, rightPrevLz;
        public float rightPrevRx, rightPrevRy, rightPrevRz;
        public byte rightChainStyle = -1;
    }

    /** 零 GC 原始数组环形缓冲池（支持独立实例化供 JUnit 单元测试与百车压测）。 */
    public static final class RingPool {
        private final boolean[] active = new boolean[MAX_SEGMENTS];
        private final float[] cx = new float[MAX_SEGMENTS];
        private final float[] cy = new float[MAX_SEGMENTS];
        private final float[] cz = new float[MAX_SEGMENTS];
        // 4 个 CCW 贴地世界顶点（v0=后左, v1=后右, v2=前右, v3=前左）
        private final float[] verts = new float[MAX_SEGMENTS * 12];
        private final float[] nx = new float[MAX_SEGMENTS];
        private final float[] ny = new float[MAX_SEGMENTS];
        private final float[] nz = new float[MAX_SEGMENTS];
        private final byte[] styleSlot = new byte[MAX_SEGMENTS];
        private final float[] vSpanRatio = new float[MAX_SEGMENTS];
        private final float[] darkenAlpha = new float[MAX_SEGMENTS];
        private final long[] spawnMs = new long[MAX_SEGMENTS];
        private final long[] lifeMs = new long[MAX_SEGMENTS];

        private int head = 0;
        private int liveApprox = 0;

        private final Map<Integer, VehicleTrackStampState> vehicleStates = new ConcurrentHashMap<>();

        public VehicleTrackStampState getOrCreateVehicleState(int entityId) {
            return vehicleStates.computeIfAbsent(entityId, id -> new VehicleTrackStampState());
        }

        public void removeVehicle(int entityId) {
            vehicleStates.remove(entityId);
        }

        public void clear() {
            for (int i = 0; i < MAX_SEGMENTS; i++) {
                active[i] = false;
            }
            head = 0;
            liveApprox = 0;
            vehicleStates.clear();
        }

        public int getHead() {
            return head;
        }

        public int countAlive(long nowMs) {
            int n = 0;
            for (int i = 0; i < MAX_SEGMENTS; i++) {
                if (active[i] && (nowMs - spawnMs[i]) < lifeMs[i]) {
                    n++;
                }
            }
            return n;
        }

        public byte getStyleAt(int slot) {
            return styleSlot[Math.floorMod(slot, MAX_SEGMENTS)];
        }

        public float getDarkenAlphaAt(int slot) {
            return darkenAlpha[Math.floorMod(slot, MAX_SEGMENTS)];
        }

        public float getCenterYAt(int slot) {
            return cy[Math.floorMod(slot, MAX_SEGMENTS)];
        }

        /** 读取指定槽位第 vertIdx (0..3) 个顶点的坐标（用于无缝首尾拼接单元测试校验）。 */
        public float[] getVertexAt(int slot, int vertIdx) {
            int s = Math.floorMod(slot, MAX_SEGMENTS);
            int base = s * 12 + (vertIdx & 3) * 3;
            return new float[]{verts[base], verts[base + 1], verts[base + 2]};
        }

        /**
         * 尝试沿指定侧履带首尾无缝压入一段纯压暗履带印：
         * <ul>
         *   <li>仅在位移 {@code >= 0.45 m} 或偏航变化 {@code >= 8°} 时触发；</li>
         *   <li>当进入公路直线、涉水或离地跳跃时自动断开丝带链防拉丝，重新压入时自动起新带；</li>
         *   <li>严格使用实际位移方向构建左右边缘并首尾复用上一格前沿顶点，0 重叠防接缝变黑、前进倒车均法线朝上。</li>
         * </ul>
         */
        public boolean tryStampSide(
                int entityId,
                boolean leftSide,
                boolean grounded,
                double worldX,
                double groundSurfaceY,
                double worldZ,
                float fwdX, float fwdY, float fwdZ,
                float upX, float upY, float upZ,
                double yawRad,
                double trackWidthM,
                double trackDiffMps,
                double yawRateRadPerSec,
                double decelMps2,
                VehicleVfxBudgetManager.SurfaceKind surfaceKind,
                byte vehicleTrackStyle,
                float targetDarkenAlpha,
                long nowMs
        ) {
            VehicleTrackStampState st = getOrCreateVehicleState(entityId);
            if (!grounded || surfaceKind == null) {
                breakChain(st, leftSide);
                return false;
            }

            boolean hasLast = leftSide ? st.hasLeft : st.hasRight;
            double prevX = leftSide ? st.lastLx : st.lastRx;
            double prevY = leftSide ? st.lastLy : st.lastRy;
            double prevZ = leftSide ? st.lastLz : st.lastRz;
            double prevYaw = leftSide ? st.lastLeftYawRad : st.lastRightYawRad;

            double dx = worldX - prevX;
            double dy = groundSurfaceY - prevY;
            double dz = worldZ - prevZ;
            double distSq = dx * dx + dy * dy + dz * dz;
            double dYaw = Math.abs(wrapRad(yawRad - prevYaw));

            // 首次采样或长距传送/跃起：仅刷新锚点并断开丝带链
            if (!hasLast || distSq > MAX_CHAIN_LINK_DIST_SQ) {
                recordAnchor(st, leftSide, worldX, groundSurfaceY, worldZ, yawRad);
                breakChain(st, leftSide);
                return false;
            }
            if (distSq < MIN_STEP_DIST_SQ && dYaw < MIN_YAW_STEP_RAD) {
                return false;
            }

            // 先推进锚点（即使公路直线或涉水不落印，也保证离开时不拉丝）
            recordAnchor(st, leftSide, worldX, groundSurfaceY, worldZ, yawRad);

            if (!VehicleVfxBudgetManager.shouldStampTrackMark(surfaceKind, trackDiffMps, yawRateRadPerSec, decelMps2)
                    || surfaceKind.rutLifetimeMs <= 0L) {
                breakChain(st, leftSide);
                return false;
            }

            // 硬质公路仅滑移/急刹/中心转向使用双道橡胶擦痕样式，软地面严格采用当前载具自身履带板样式
            byte resolvedStyle = surfaceKind == VehicleVfxBudgetManager.SurfaceKind.HARD_ROAD
                    ? STYLE_ROAD_SKID
                    : (byte) (vehicleTrackStyle & 3);

            // 归一化贴地法向（始终朝上 +Y 兼顾斜坡）
            float unx = upX;
            float uny = Math.max(0.35f, upY);
            float unz = upZ;
            float uLen = (float) Math.sqrt(unx * unx + uny * uny + unz * unz);
            if (uLen < 1.0e-5f) {
                unx = 0f; uny = 1f; unz = 0f;
            } else {
                unx /= uLen; uny /= uLen; unz /= uLen;
            }

            // 以实际贴地位移方向为行进轴（若原地中心转向位移极小则回退至车体前向），确保前进/倒车绕序均朝上！
            float moveX = (float) dx;
            float moveY = (float) dy;
            float moveZ = (float) dz;
            float dotMU = moveX * unx + moveY * uny + moveZ * unz;
            moveX -= dotMU * unx;
            moveY -= dotMU * uny;
            moveZ -= dotMU * unz;
            float mLen = (float) Math.sqrt(moveX * moveX + moveY * moveY + moveZ * moveZ);
            boolean purePivot = (mLen < 0.12f);
            if (purePivot) {
                float dotFU = fwdX * unx + fwdY * uny + fwdZ * unz;
                moveX = fwdX - dotFU * unx;
                moveY = fwdY - dotFU * uny;
                moveZ = fwdZ - dotFU * unz;
                mLen = (float) Math.sqrt(moveX * moveX + moveY * moveY + moveZ * moveZ);
                if (mLen < 1.0e-5f) {
                    moveX = (float) -Math.sin(yawRad);
                    moveY = 0f;
                    moveZ = (float) Math.cos(yawRad);
                    mLen = 1f;
                }
            }
            float fx = moveX / mLen;
            float fy = moveY / mLen;
            float fz = moveZ / mLen;

            // side = moveDir × up（右手系右侧，保证 v0->v1->v2->v3 为朝上 +Y 的 CCW 正面）
            float sx = fy * unz - fz * uny;
            float sy = fz * unx - fx * unz;
            float sz = fx * uny - fy * unx;
            float sLen = (float) Math.sqrt(sx * sx + sy * sy + sz * sz);
            if (sLen < 1.0e-5f) return false;
            sx /= sLen; sy /= sLen; sz /= sLen;

            float halfW = (float) Math.max(0.26, Math.min(0.45, trackWidthM * 0.5));
            float currPx = (float) worldX + unx * SURFACE_LIFT_M;
            float currPy = (float) groundSurfaceY + uny * SURFACE_LIFT_M;
            float currPz = (float) worldZ + unz * SURFACE_LIFT_M;

            float currLeftX = currPx - sx * halfW;
            float currLeftY = currPy - sy * halfW;
            float currLeftZ = currPz - sz * halfW;
            float currRightX = currPx + sx * halfW;
            float currRightY = currPy + sy * halfW;
            float currRightZ = currPz + sz * halfW;

            float backLeftX = 0f, backLeftY = 0f, backLeftZ = 0f;
            float backRightX = 0f, backRightY = 0f, backRightZ = 0f;

            boolean canChain = !purePivot
                    && (leftSide ? st.hasLeftChainEdge : st.hasRightChainEdge)
                    && ((leftSide ? st.leftChainStyle : st.rightChainStyle) == resolvedStyle);

            if (canChain) {
                backLeftX = leftSide ? st.leftPrevLx : st.rightPrevLx;
                backLeftY = leftSide ? st.leftPrevLy : st.rightPrevLy;
                backLeftZ = leftSide ? st.leftPrevLz : st.rightPrevLz;
                backRightX = leftSide ? st.leftPrevRx : st.rightPrevRx;
                backRightY = leftSide ? st.leftPrevRy : st.rightPrevRy;
                backRightZ = leftSide ? st.leftPrevRz : st.rightPrevRz;
                // 若车辆突然从前进切倒车（前缘与上段后缘方向反转），自动起新链防止交叉蝶形面！
                float edgeVecX = currLeftX - backLeftX;
                float edgeVecY = currLeftY - backLeftY;
                float edgeVecZ = currLeftZ - backLeftZ;
                float backSideX = backRightX - backLeftX;
                float backSideY = backRightY - backLeftY;
                float backSideZ = backRightZ - backLeftZ;
                // (backSide × edgeVec) · up < 0 说明翻面或反转，强制起新段保证法线朝上
                float crossX = backSideY * edgeVecZ - backSideZ * edgeVecY;
                float crossY = backSideZ * edgeVecX - backSideX * edgeVecZ;
                float crossZ = backSideX * edgeVecY - backSideY * edgeVecX;
                if ((crossX * unx + crossY * uny + crossZ * unz) <= 0.02f) {
                    canChain = false;
                }
            }

            float segLen;
            if (!canChain) {
                float backLen = purePivot ? 0.52f : Math.max(0.45f, Math.min(0.85f, mLen));
                float backPx = purePivot ? (currPx - fx * (backLen * 0.5f)) : ((float) prevX + unx * SURFACE_LIFT_M);
                float backPy = purePivot ? (currPy - fy * (backLen * 0.5f)) : ((float) prevY + uny * SURFACE_LIFT_M);
                float backPz = purePivot ? (currPz - fz * (backLen * 0.5f)) : ((float) prevZ + unz * SURFACE_LIFT_M);
                if (purePivot) {
                    currLeftX = currPx + fx * (backLen * 0.5f) - sx * halfW;
                    currLeftY = currPy + fy * (backLen * 0.5f) - sy * halfW;
                    currLeftZ = currPz + fz * (backLen * 0.5f) - sz * halfW;
                    currRightX = currPx + fx * (backLen * 0.5f) + sx * halfW;
                    currRightY = currPy + fy * (backLen * 0.5f) + sy * halfW;
                    currRightZ = currPz + fz * (backLen * 0.5f) + sz * halfW;
                }
                backLeftX = backPx - sx * halfW;
                backLeftY = backPy - sy * halfW;
                backLeftZ = backPz - sz * halfW;
                backRightX = backPx + sx * halfW;
                backRightY = backPy + sy * halfW;
                backRightZ = backPz + sz * halfW;
                segLen = backLen;
            } else {
                segLen = mLen;
            }

            // 记录本段前沿作为下一段的后沿，实现 0 重叠 0 缝隙连续带状履带印
            if (!purePivot) {
                if (leftSide) {
                    st.hasLeftChainEdge = true;
                    st.leftPrevLx = currLeftX; st.leftPrevLy = currLeftY; st.leftPrevLz = currLeftZ;
                    st.leftPrevRx = currRightX; st.leftPrevRy = currRightY; st.leftPrevRz = currRightZ;
                    st.leftChainStyle = resolvedStyle;
                } else {
                    st.hasRightChainEdge = true;
                    st.rightPrevLx = currLeftX; st.rightPrevLy = currLeftY; st.rightPrevLz = currLeftZ;
                    st.rightPrevRx = currRightX; st.rightPrevRy = currRightY; st.rightPrevRz = currRightZ;
                    st.rightChainStyle = resolvedStyle;
                }
            } else {
                breakChain(st, leftSide);
            }

            int slot = head;
            head = (head + 1) % MAX_SEGMENTS;
            if (!active[slot]) {
                active[slot] = true;
                liveApprox++;
            }

            cx[slot] = 0.25f * (backLeftX + backRightX + currRightX + currLeftX);
            cy[slot] = 0.25f * (backLeftY + backRightY + currRightY + currLeftY);
            cz[slot] = 0.25f * (backLeftZ + backRightZ + currRightZ + currLeftZ);
            nx[slot] = unx;
            ny[slot] = uny;
            nz[slot] = unz;

            int base = slot * 12;
            // v0=后左, v1=后右, v2=前右, v3=前左（严格 CCW 朝上）
            verts[base]     = backLeftX;  verts[base + 1]  = backLeftY;  verts[base + 2]  = backLeftZ;
            verts[base + 3] = backRightX; verts[base + 4]  = backRightY; verts[base + 5]  = backRightZ;
            verts[base + 6] = currRightX; verts[base + 7]  = currRightY; verts[base + 8]  = currRightZ;
            verts[base + 9] = currLeftX;  verts[base + 10] = currLeftY;  verts[base + 11] = currLeftZ;

            styleSlot[slot] = resolvedStyle;
            // 每 0.68 m 对应 1 整幅象限（约 4 节真实履带板节距），按实际段长比例截取 V 防拉伸变形
            vSpanRatio[slot] = Math.max(0.45f, Math.min(1.0f, segLen / 0.68f));
            darkenAlpha[slot] = Math.max(0.12f, Math.min(0.62f, targetDarkenAlpha));
            spawnMs[slot] = nowMs;
            lifeMs[slot] = surfaceKind.rutLifetimeMs;
            return true;
        }

        private static void recordAnchor(
                VehicleTrackStampState st,
                boolean leftSide,
                double x, double y, double z,
                double yawRad
        ) {
            if (leftSide) {
                st.hasLeft = true;
                st.lastLx = x; st.lastLy = y; st.lastLz = z;
                st.lastLeftYawRad = yawRad;
            } else {
                st.hasRight = true;
                st.lastRx = x; st.lastRy = y; st.lastRz = z;
                st.lastRightYawRad = yawRad;
            }
        }

        private static void breakChain(VehicleTrackStampState st, boolean leftSide) {
            if (leftSide) {
                st.hasLeftChainEdge = false;
                st.leftChainStyle = -1;
            } else {
                st.hasRightChainEdge = false;
                st.rightChainStyle = -1;
            }
        }

        /** 单 DrawCall 批渲染全部有效且在视锥/64 m 内的纯压暗履带印（RGB 恒为 0，仅乘暗下方原纹理）。 */
        public int renderAll(
                PoseStack poseStack,
                MultiBufferSource.BufferSource bufferSource,
                Camera camera,
                long nowMs
        ) {
            if (liveApprox <= 0) return 0;
            Vec3 camPos = camera.getPosition();
            Vector3f look = camera.getLookVector();
            double camX = camPos.x;
            double camY = camPos.y;
            double camZ = camPos.z;
            float lx = look.x;
            float ly = look.y;
            float lz = look.z;

            RenderType renderType = RenderType.entityTranslucent(TRACK_DARKEN_MASK_ATLAS);
            VertexConsumer consumer = null;
            Matrix4f poseMat = null;
            Matrix3f normMat = null;
            int drawn = 0;
            int aliveRemaining = 0;

            for (int i = 0; i < MAX_SEGMENTS; i++) {
                if (!active[i]) continue;
                long age = nowMs - spawnMs[i];
                long ttl = lifeMs[i];
                if (age < 0L || age >= ttl) {
                    active[i] = false;
                    continue;
                }
                aliveRemaining++;

                double dx = cx[i] - camX;
                double dy = cy[i] - camY;
                double dz = cz[i] - camZ;
                double d2 = dx * dx + dy * dy + dz * dz;
                if (d2 > RENDER_DIST_SQ) continue;
                if (d2 > 16.0 && (dx * lx + dy * ly + dz * lz) < -1.8) continue;

                float lifeRatio = (float) age / (float) ttl;
                float fade = lifeRatio > 0.75f ? Math.max(0.0f, (1.0f - lifeRatio) * 4.0f) : 1.0f;
                float alpha = darkenAlpha[i] * fade;
                if (alpha <= 0.015f) continue;

                if (consumer == null) {
                    poseStack.pushPose();
                    poseStack.translate(-camX, -camY, -camZ);
                    poseMat = poseStack.last().pose();
                    normMat = poseStack.last().normal();
                    consumer = bufferSource.getBuffer(renderType);
                }

                int q = styleSlot[i] & 3;
                float u0 = ((q & 1) == 0 ? 0.0f : 0.5f) + UV_PAD;
                float u1 = ((q & 1) == 0 ? 0.5f : 1.0f) - UV_PAD;
                float vTop = ((q & 2) == 0 ? 0.0f : 0.5f) + UV_PAD;
                float vBot = vTop + (0.5f - UV_PAD * 2.0f) * vSpanRatio[i];

                float nxi = nx[i];
                float nyi = ny[i];
                float nzi = nz[i];
                int base = i * 12;

                // RGB 严格恒为 (0, 0, 0) + FULL_BRIGHT，保证在任意昼夜光照下均纯正按 (1 - maskAlpha * alpha) 乘暗原地面纹理！
                consumer.vertex(poseMat, verts[base], verts[base + 1], verts[base + 2])
                        .color(0.0f, 0.0f, 0.0f, alpha).uv(u0, vBot)
                        .overlayCoords(OverlayTexture.NO_OVERLAY).uv2(LightTexture.FULL_BRIGHT)
                        .normal(normMat, nxi, nyi, nzi).endVertex();
                consumer.vertex(poseMat, verts[base + 3], verts[base + 4], verts[base + 5])
                        .color(0.0f, 0.0f, 0.0f, alpha).uv(u1, vBot)
                        .overlayCoords(OverlayTexture.NO_OVERLAY).uv2(LightTexture.FULL_BRIGHT)
                        .normal(normMat, nxi, nyi, nzi).endVertex();
                consumer.vertex(poseMat, verts[base + 6], verts[base + 7], verts[base + 8])
                        .color(0.0f, 0.0f, 0.0f, alpha).uv(u1, vTop)
                        .overlayCoords(OverlayTexture.NO_OVERLAY).uv2(LightTexture.FULL_BRIGHT)
                        .normal(normMat, nxi, nyi, nzi).endVertex();
                consumer.vertex(poseMat, verts[base + 9], verts[base + 10], verts[base + 11])
                        .color(0.0f, 0.0f, 0.0f, alpha).uv(u0, vTop)
                        .overlayCoords(OverlayTexture.NO_OVERLAY).uv2(LightTexture.FULL_BRIGHT)
                        .normal(normMat, nxi, nyi, nzi).endVertex();
                drawn++;
            }

            liveApprox = aliveRemaining;
            if (consumer != null) {
                poseStack.popPose();
                bufferSource.endBatch(renderType);
            }
            return drawn;
        }
    }

    public static final RingPool POOL = new RingPool();
    private static ClientLevel lastRenderedLevel = null;

    private TrackMarkGroundRenderer() {}

    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        // 已按要求停用自定义履带印绘制，直接改用 YWZJ 原生 TrackParticle 履带印。
    }

    @SubscribeEvent
    public static void onLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        clearAll();
    }

    public static void removeVehicle(int entityId) {
        POOL.removeVehicle(entityId);
    }

    public static void clearAll() {
        POOL.clear();
        lastRenderedLevel = null;
    }

    private static double wrapRad(double rad) {
        double w = rad % (Math.PI * 2.0);
        if (w > Math.PI) w -= Math.PI * 2.0;
        if (w <= -Math.PI) w += Math.PI * 2.0;
        return w;
    }
}
