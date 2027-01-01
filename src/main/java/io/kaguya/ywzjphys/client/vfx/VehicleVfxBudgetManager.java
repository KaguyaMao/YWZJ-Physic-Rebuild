package io.kaguya.ywzjphys.client.vfx;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;

/**
 * 百车百帧（100 Vehicles @ 100 FPS）通用载具 VFX 全局预算调度器、六大地表材质识别与零 GC 缓存器，
 * 以及零车型硬编码的武器弹种分类器。
 *
 * <p>核心工程契约：
 * <ol>
 *   <li>每客户端 tick（20 Hz）按距主摄像机距离平方 {@code distSq} 将活跃受管载具分为三档：
 *       <ul>
 *         <li>{@link LodTier#TIER_A_NEAR}（{@code <= 42 m}，单 tick 最多前 {@value #MAX_NEAR_VEHICLES} 辆）：
 *             满血双股卷尘 + 抛泥/雪块 + 涉水压浪 + 排气管烟雾 + 贴地履带车辙印；</li>
 *         <li>{@link LodTier#TIER_B_MID}（{@code 42–80 m}，单 tick 最多 {@value #MAX_MID_VEHICLES} 辆）：
 *             自动 1/3 降频仅主体大卷尘，跳过抛泥/细尾气/车辙印；</li>
 *         <li>{@link LodTier#TIER_C_CULLED}（{@code > 80 m} 或超出名额）：
 *             零行驶粒子、零尾气、零车辙印、零方块材质查表。</li>
 *       </ul>
 *   </li>
 *   <li>全图单 tick 行驶/尾气 LumenFX 发射严格封顶 {@value #MAX_DRIVE_SPAWNS_PER_TICK} 次，
 *       开火大事件采用独立配额 {@value #MAX_FIRE_SPAWNS_PER_TICK} 次，防止百车齐行挤占主炮开火特效。</li>
 *   <li>所有核心分档、配额、地形色带与弹种分类逻辑均提供无 Minecraft 依赖的纯静态入口，可直接由 JUnit 百车压测验证。</li>
 * </ol>
 */
public final class VehicleVfxBudgetManager {
    public static final double NEAR_DIST_M = 42.0;
    public static final double MID_DIST_M = 80.0;
    public static final double NEAR_DIST_SQ = NEAR_DIST_M * NEAR_DIST_M;
    public static final double MID_DIST_SQ = MID_DIST_M * MID_DIST_M;

    public static final int MAX_NEAR_VEHICLES = 14;
    public static final int MAX_MID_VEHICLES = 12;
    public static final int MAX_DRIVE_SPAWNS_PER_TICK = 18;
    public static final int MAX_FIRE_SPAWNS_PER_TICK = 8;

    /** 同一辆车停留在同一整数方块格内时的地形重采周期（ticks，0.5 秒）。 */
    public static final long SURFACE_CACHE_TTL_TICKS = 10L;

    public enum LodTier {
        TIER_A_NEAR,
        TIER_B_MID,
        TIER_C_CULLED
    }

    /** GHPC 六大地表材质大类（对应 track_rut_pixel.png 2×2 四象限与差异化触发阈值）。 */
    public enum SurfaceKind {
        SOIL_GRASS(0, 30_000L, 1.6f, 3.2f, true, false),
        SAND(1, 24_000L, 1.3f, 2.5f, true, false),
        SNOW_ICE(2, 35_000L, 1.4f, 2.0f, true, false),
        GRAVEL(0, 16_000L, 2.2f, 3.5f, true, false),
        HARD_ROAD(3, 14_000L, 5.5f, 9.0f, false, true),
        WATER(-1, 0L, 0.8f, 999.0f, false, false);

        /** 对应 track_rut_pixel.png 象限编号（0=泥草, 1=沙脊, 2=雪辙, 3=公路滑移胶痕, -1=无车辙）。 */
        public final byte rutQuadrant;
        /** 车辙印基础留存时长（毫秒）。 */
        public final long rutLifetimeMs;
        /** 常规行驶扬尘/涉水起播速度阈值（m/s）。 */
        public final float dustMinSpeedMps;
        /** 履带高速抛块起播速度阈值（m/s）。 */
        public final float clodMinSpeedMps;
        /** 直线正常行驶是否留泥/沙/雪/砾持久车辙印。 */
        public final boolean leavesNormalRut;
        /** 是否仅在滑移/急刹/中心转向时留象限 3 橡胶擦痕。 */
        public final boolean leavesSkidMarkOnly;

        SurfaceKind(
                int rutQuadrant,
                long rutLifetimeMs,
                float dustMinSpeedMps,
                float clodMinSpeedMps,
                boolean leavesNormalRut,
                boolean leavesSkidMarkOnly
        ) {
            this.rutQuadrant = (byte) rutQuadrant;
            this.rutLifetimeMs = rutLifetimeMs;
            this.dustMinSpeedMps = dustMinSpeedMps;
            this.clodMinSpeedMps = clodMinSpeedMps;
            this.leavesNormalRut = leavesNormalRut;
            this.leavesSkidMarkOnly = leavesSkidMarkOnly;
        }
    }

    /** 零车型硬编码武器开火特效分类（用于主炮分弹种、机枪与烟幕弹）。 */
    public enum WeaponVfxClass {
        MAIN_APFSDS(0),
        MAIN_HE_HEAT(1),
        MACHINE_GUN(2),
        SMOKE_LAUNCHER(3);

        public final int code;

        WeaponVfxClass(int code) {
            this.code = code;
        }

        public static WeaponVfxClass byCode(int code) {
            return switch (code) {
                case 1 -> MAIN_HE_HEAT;
                case 2 -> MACHINE_GUN;
                case 3 -> SMOKE_LAUNCHER;
                default -> MAIN_APFSDS;
            };
        }
    }

    /** 可复用的零 GC 单车地表采样缓存。 */
    public static final class SurfaceSample {
        public SurfaceKind kind = SurfaceKind.SOIL_GRASS;
        public float dustR = 0.61f;
        public float dustG = 0.57f;
        public float dustB = 0.43f;
        public float dustAlphaScale = 1.0f;
        public float rutR = 0.58f;
        public float rutG = 0.46f;
        public float rutB = 0.34f;
        public float rutAlpha = 0.78f;
        public double surfaceY = 0.0;
        public double waterSurfaceY = 0.0;
        public boolean rainingWet = false;
        public boolean hasValidGround = false;

        public int cachedBlockX = Integer.MIN_VALUE;
        public int cachedBlockY = Integer.MIN_VALUE;
        public int cachedBlockZ = Integer.MIN_VALUE;
        public long cachedTick = Long.MIN_VALUE;

        public boolean isCacheValid(int bx, int by, int bz, long nowTick) {
            return cachedBlockX == bx
                    && cachedBlockY == by
                    && cachedBlockZ == bz
                    && (nowTick - cachedTick) < SURFACE_CACHE_TTL_TICKS;
        }
    }

    private long currentTick = -1L;
    private int driveSpawnsThisTick = 0;
    private int fireSpawnsThisTick = 0;

    /** 复用的排序索引临时缓冲，稳态运行 0 分配。 */
    private int[] sortIndices = new int[128];

    public static final VehicleVfxBudgetManager INSTANCE = new VehicleVfxBudgetManager();

    public VehicleVfxBudgetManager() {}

    /** 在每个客户端 tick 开始时重置全局粒子发射计数器。 */
    public void beginTick(long tickIndex) {
        if (this.currentTick != tickIndex) {
            this.currentTick = tickIndex;
            this.driveSpawnsThisTick = 0;
            this.fireSpawnsThisTick = 0;
        }
    }

    public long getCurrentTick() {
        return currentTick;
    }

    public int getDriveSpawnsThisTick() {
        return driveSpawnsThisTick;
    }

    public int getFireSpawnsThisTick() {
        return fireSpawnsThisTick;
    }

    /** 尝试消耗 1 次行驶/尾气/涉水 VFX 配额。 */
    public boolean tryConsumeDriveBudget() {
        if (driveSpawnsThisTick >= MAX_DRIVE_SPAWNS_PER_TICK) {
            return false;
        }
        driveSpawnsThisTick++;
        return true;
    }

    /** 尝试消耗 1 次主炮/机枪/烟幕弹独立开火 VFX 配额。 */
    public boolean tryConsumeFireBudget() {
        if (fireSpawnsThisTick >= MAX_FIRE_SPAWNS_PER_TICK) {
            return false;
        }
        fireSpawnsThisTick++;
        return true;
    }

    /**
     * 百车百帧 O(N log N) 零 GC 距离分档：
     * 按距主相机距离平方 {@code distSq} 从近到远排序，依次授予前 {@value #MAX_NEAR_VEHICLES} 辆近景车
     * {@link LodTier#TIER_A_NEAR} 与前 {@value #MAX_MID_VEHICLES} 辆中景车 {@link LodTier#TIER_B_MID}，
     * 其余一律 {@link LodTier#TIER_C_CULLED}。
     */
    public void assignLodTiers(
            double[] distSq,
            boolean[] eligible,
            int count,
            LodTier[] outTiers
    ) {
        if (count <= 0) return;
        if (sortIndices.length < count) {
            int nextCap = sortIndices.length;
            while (nextCap < count) nextCap <<= 1;
            sortIndices = new int[nextCap];
        }
        int activeCount = 0;
        for (int i = 0; i < count; i++) {
            outTiers[i] = LodTier.TIER_C_CULLED;
            if (eligible[i] && Double.isFinite(distSq[i]) && distSq[i] <= MID_DIST_SQ) {
                sortIndices[activeCount++] = i;
            }
        }
        if (activeCount == 0) return;

        // 轻量插入排序（实际活跃车一般 <= 120 辆，近乎有序时极快且零装箱分配）
        for (int i = 1; i < activeCount; i++) {
            int key = sortIndices[i];
            double keyDist = distSq[key];
            int j = i - 1;
            while (j >= 0 && distSq[sortIndices[j]] > keyDist) {
                sortIndices[j + 1] = sortIndices[j];
                j--;
            }
            sortIndices[j + 1] = key;
        }

        int nearGranted = 0;
        int midGranted = 0;
        for (int k = 0; k < activeCount; k++) {
            int idx = sortIndices[k];
            double d2 = distSq[idx];
            if (d2 <= NEAR_DIST_SQ && nearGranted < MAX_NEAR_VEHICLES) {
                outTiers[idx] = LodTier.TIER_A_NEAR;
                nearGranted++;
            } else if (midGranted < MAX_MID_VEHICLES) {
                outTiers[idx] = LodTier.TIER_B_MID;
                midGranted++;
            } else {
                break;
            }
        }
    }

    /**
     * 零车型硬编码武器开火特效分类器：
     * 自动识别烟幕弹发射器、同轴/顶置机枪、主炮 HEAT/HE/HESH 与主炮 APFSDS。
     */
    public static WeaponVfxClass classifyWeapon(
            @Nullable ResourceLocation weaponId,
            double caliberMm,
            boolean drivesBarrelSlide
    ) {
        String path = weaponId != null ? weaponId.getPath().toLowerCase(Locale.ROOT) : "";
        if (path.contains("smoke") || path.contains("decoy") || path.contains("tucha") || path.contains("chaff")) {
            return WeaponVfxClass.SMOKE_LAUNCHER;
        }
        if (caliberMm > 0.0 && caliberMm < 50.0) {
            return WeaponVfxClass.MACHINE_GUN;
        }
        if (caliberMm <= 0.0 && !drivesBarrelSlide) {
            if (path.contains("coax") || path.contains("rws") || path.contains("762") || path.contains("127")
                    || path.contains("7.62") || path.contains("12.7") || path.contains("14.5")
                    || path.contains("mg") || path.contains("gun_") || path.contains("autocannon")) {
                return WeaponVfxClass.MACHINE_GUN;
            }
        }
        boolean explicitAp = path.contains("apfsds") || path.contains("sabot") || path.contains("apds")
                || path.endsWith("_ap") || path.contains("_ap_");
        if (!explicitAp && (path.contains("heat") || path.contains("hesh") || path.contains("frag")
                || path.contains("_he_") || path.endsWith("_he") || path.contains("high_explosive"))) {
            return WeaponVfxClass.MAIN_HE_HEAT;
        }
        return WeaponVfxClass.MAIN_APFSDS;
    }

    /**
     * 纯算法地表车辙印判定（供运行时与 JUnit 单元测试共用）：
     * 泥/草/沙/雪/砾直线行驶即留持久印痕；公路/石面直线慢行不印泥辙，仅急刹/中心转向/滑移留象限 3 橡胶擦痕；涉水不留印。
     */
    public static boolean shouldStampTrackMark(
            SurfaceKind kind,
            double trackDiffMps,
            double yawRateRadPerSec,
            double decelMps2
    ) {
        if (kind == null || kind == SurfaceKind.WATER) return false;
        if (kind.leavesNormalRut) return true;
        if (kind.leavesSkidMarkOnly) {
            return Math.abs(trackDiffMps) >= 2.2
                    || Math.abs(yawRateRadPerSec) >= 0.40
                    || decelMps2 >= 5.5;
        }
        return false;
    }

    /**
     * 零 GC 地表采样与缓存：
     * 自动兼容 MC 原版方块、半砖、雪层及 Esterrin 1–8 层平滑微地形碰撞箱精确高度。
     */
    public static void sampleSurfaceCached(
            ClientLevel level,
            double worldX,
            double groundProbeY,
            double worldZ,
            long nowTick,
            BlockPos.MutableBlockPos scratchPos,
            SurfaceSample out
    ) {
        int bx = (int) Math.floor(worldX);
        int by = (int) Math.floor(groundProbeY);
        int bz = (int) Math.floor(worldZ);
        if (out.isCacheValid(bx, by, bz, nowTick)) {
            return;
        }
        out.cachedBlockX = bx;
        out.cachedBlockY = by;
        out.cachedBlockZ = bz;
        out.cachedTick = nowTick;
        out.hasValidGround = false;

        // 1. 优先检测水体（车底/履带 ±0.6m 涉水即抑制干尘并改喷像素水花）
        for (int dy = 1; dy >= -1; dy--) {
            scratchPos.set(bx, by + dy, bz);
            FluidState fs = level.getFluidState(scratchPos);
            if (!fs.isEmpty() && fs.is(FluidTags.WATER)) {
                out.kind = SurfaceKind.WATER;
                out.dustR = 0.91f;
                out.dustG = 0.96f;
                out.dustB = 0.99f;
                out.dustAlphaScale = 1.0f;
                out.waterSurfaceY = scratchPos.getY() + Math.max(0.15, fs.getOwnHeight());
                out.surfaceY = out.waterSurfaceY;
                out.rainingWet = true;
                out.hasValidGround = true;
                return;
            }
        }

        // 2. 向下探测实心地表（兼容 Esterrin 1–8 层微地形和 MC 半砖/雪层碰撞顶面）
        for (int dy = 1; dy >= -3; dy--) {
            scratchPos.set(bx, by + dy, bz);
            BlockState bs = level.getBlockState(scratchPos);
            if (bs.isAir() || !bs.getFluidState().isEmpty()) {
                continue;
            }
            VoxelShape shape = bs.getCollisionShape(level, scratchPos);
            double topOffset = shape.isEmpty()
                    ? (bs.is(Blocks.SNOW) ? 0.125 : 0.0)
                    : shape.max(Direction.Axis.Y);
            if (topOffset <= 1.0e-4) {
                continue;
            }
            out.surfaceY = scratchPos.getY() + topOffset;
            out.hasValidGround = true;
            boolean raining = level.isRainingAt(scratchPos.above());
            out.rainingWet = raining;
            classifyBlockState(level, scratchPos, bs, raining, out);
            return;
        }

        // 悬空或未命中实心面时保持安全默认
        out.kind = SurfaceKind.SOIL_GRASS;
        out.dustR = 0.61f;
        out.dustG = 0.57f;
        out.dustB = 0.43f;
        out.dustAlphaScale = 0.7f;
        out.surfaceY = groundProbeY;
    }

    /** 将真实 MC 方块映射为 GHPC 六大地表分类、扬尘 RGB 与车辙印色带。 */
    public static void classifyBlockState(
            ClientLevel level,
            BlockPos pos,
            BlockState bs,
            boolean raining,
            SurfaceSample out
    ) {
        Block block = bs.getBlock();
        String path = block.builtInRegistryHolder().key().location().getPath().toLowerCase(Locale.ROOT);

        if (bs.is(Blocks.SNOW) || bs.is(Blocks.SNOW_BLOCK) || bs.is(Blocks.POWDER_SNOW)
                || bs.is(BlockTags.ICE) || path.contains("snow") || path.contains("ice")) {
            out.kind = SurfaceKind.SNOW_ICE;
            out.dustR = 0.92f;
            out.dustG = 0.95f;
            out.dustB = 0.98f;
            out.dustAlphaScale = 0.95f;
            out.rutR = 0.72f;
            out.rutG = 0.80f;
            out.rutB = 0.89f;
            out.rutAlpha = 0.80f;
            return;
        }

        if (bs.is(Blocks.RED_SAND) || bs.is(Blocks.RED_SANDSTONE) || bs.is(BlockTags.TERRACOTTA)
                || path.contains("red_sand")) {
            out.kind = SurfaceKind.SAND;
            out.dustR = 0.78f;
            out.dustG = 0.49f;
            out.dustB = 0.30f;
            out.dustAlphaScale = raining ? 0.50f : 1.08f;
            out.rutR = 0.68f;
            out.rutG = 0.40f;
            out.rutB = 0.24f;
            out.rutAlpha = 0.82f;
            applyRainDarken(out, raining);
            return;
        }

        if (bs.is(BlockTags.SAND) || bs.is(Blocks.SANDSTONE) || bs.is(Blocks.SMOOTH_SANDSTONE)
                || path.contains("sand")) {
            out.kind = SurfaceKind.SAND;
            out.dustR = 0.85f;
            out.dustG = 0.72f;
            out.dustB = 0.55f;
            out.dustAlphaScale = raining ? 0.50f : 1.10f;
            out.rutR = 0.78f;
            out.rutG = 0.65f;
            out.rutB = 0.47f;
            out.rutAlpha = 0.82f;
            applyRainDarken(out, raining);
            return;
        }

        if (bs.is(Blocks.GRAVEL) || bs.is(Blocks.COARSE_DIRT) || path.contains("gravel")) {
            out.kind = SurfaceKind.GRAVEL;
            out.dustR = 0.62f;
            out.dustG = 0.60f;
            out.dustB = 0.57f;
            out.dustAlphaScale = raining ? 0.45f : 0.88f;
            out.rutR = 0.52f;
            out.rutG = 0.50f;
            out.rutB = 0.47f;
            out.rutAlpha = 0.72f;
            applyRainDarken(out, raining);
            return;
        }

        if (bs.is(Blocks.GRASS_BLOCK) || bs.is(Blocks.MOSS_BLOCK) || bs.is(Blocks.PODZOL)
                || bs.is(BlockTags.DIRT) || bs.is(Blocks.MUD) || bs.is(Blocks.FARMLAND)
                || path.contains("grass") || path.contains("dirt") || path.contains("mud") || path.contains("soil")) {
            out.kind = SurfaceKind.SOIL_GRASS;
            boolean muddy = bs.is(Blocks.MUD) || bs.is(Blocks.DIRT) || bs.is(Blocks.FARMLAND) || path.contains("mud");
            if (muddy) {
                out.dustR = 0.44f;
                out.dustG = 0.34f;
                out.dustB = 0.25f;
                out.rutR = 0.40f;
                out.rutG = 0.30f;
                out.rutB = 0.21f;
            } else {
                out.dustR = 0.61f;
                out.dustG = 0.57f;
                out.dustB = 0.43f;
                out.rutR = 0.47f;
                out.rutG = 0.38f;
                out.rutB = 0.27f;
            }
            out.dustAlphaScale = raining ? 0.45f : 0.95f;
            out.rutAlpha = raining ? 0.90f : 0.78f;
            applyRainDarken(out, raining);
            return;
        }

        // 混凝土 / 沥青 / 石砖 / 岩石 / 金属：硬质公路，直线慢行不印泥辙，高速仅淡灰薄尘
        if (bs.is(BlockTags.BASE_STONE_OVERWORLD) || bs.is(Blocks.COBBLESTONE)
                || path.contains("concrete") || path.contains("asphalt") || path.contains("stone")
                || path.contains("brick") || path.contains("iron") || path.contains("steel")
                || path.contains("road") || path.contains("deepslate") || path.contains("basalt")) {
            out.kind = SurfaceKind.HARD_ROAD;
            out.dustR = 0.72f;
            out.dustG = 0.71f;
            out.dustB = 0.69f;
            out.dustAlphaScale = raining ? 0.20f : 0.35f;
            out.rutR = 0.24f;
            out.rutG = 0.24f;
            out.rutB = 0.25f;
            out.rutAlpha = 0.72f;
            return;
        }

        // 兜底：按方块地图色推导温和尘色（兼容任意第三方模组地形方块）
        out.kind = SurfaceKind.SOIL_GRASS;
        int col = bs.getMapColor(level, pos).col;
        if (col != 0) {
            out.dustR = Math.min(1f, ((col >> 16) & 0xFF) / 255f * 0.82f + 0.16f);
            out.dustG = Math.min(1f, ((col >> 8) & 0xFF) / 255f * 0.82f + 0.14f);
            out.dustB = Math.min(1f, (col & 0xFF) / 255f * 0.82f + 0.12f);
            out.rutR = out.dustR * 0.78f;
            out.rutG = out.dustG * 0.75f;
            out.rutB = out.dustB * 0.72f;
        } else {
            out.dustR = 0.64f;
            out.dustG = 0.60f;
            out.dustB = 0.52f;
            out.rutR = 0.50f;
            out.rutG = 0.44f;
            out.rutB = 0.36f;
        }
        out.dustAlphaScale = raining ? 0.45f : 0.85f;
        out.rutAlpha = 0.74f;
        applyRainDarken(out, raining);
    }

    private static void applyRainDarken(SurfaceSample out, boolean raining) {
        if (!raining) return;
        out.dustR *= 0.72f;
        out.dustG *= 0.72f;
        out.dustB *= 0.72f;
        out.rutR *= 0.78f;
        out.rutG *= 0.78f;
        out.rutB *= 0.78f;
    }
}
