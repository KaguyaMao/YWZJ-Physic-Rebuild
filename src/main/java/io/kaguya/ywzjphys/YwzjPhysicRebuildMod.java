package io.kaguya.ywzjphys;

import com.mojang.logging.LogUtils;
import io.kaguya.ywzjphys.api.RegisterYwzjPhysicsEvent;
import io.kaguya.ywzjphys.armor.VehicleArmorRegistry;
import io.kaguya.ywzjphys.armor.VehicleBfArmorAdapter;
import io.kaguya.ywzjphys.ballistics.BallisticShellRegistry;
import io.kaguya.ywzjphys.client.vfx.LumenFxLinuxNativeBootstrap;
import io.kaguya.ywzjphys.network.YwzjPhysNetwork;
import io.kaguya.ywzjphys.registry.TrackedPhysicsDataManager;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import io.kaguya.ywzjphys.runtime.PhysicsDebugService;
import io.kaguya.ywzjphys.runtime.ServerPhysicsWorldManager;
import io.kaguya.ywzjphys.runtime.VehiclePickupEventHandler;
import io.kaguya.ywzjphys.runtime.WeaponRecoilEventHandler;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.AddReloadListenerEvent;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLCommonSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import org.slf4j.Logger;

/**
 * YWZJ-Physic-Rebuild 主模组入口：
 * - 通过 Forge Jar-in-Jar 直接内嵌 Rapier 版 SparkCore；
 * - 严格遵循 Opt-in 隔离原则：默认绝不接管 ywzj_vehicle 原有载具；
 * - 一期专注履带式载具 60 Hz 多体物理地基 + 连续包络 Mesh 履带渲染。
 */
@Mod(YwzjPhysicRebuildMod.MOD_ID)
public final class YwzjPhysicRebuildMod {
    public static final String MOD_ID = "ywzj_physic_rebuild";
    public static final Logger LOGGER = LogUtils.getLogger();

    public YwzjPhysicRebuildMod() {
        DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> LumenFxLinuxNativeBootstrap::installIfNeeded);
        IEventBus modBus = FMLJavaModLoadingContext.get().getModEventBus();
        modBus.addListener(this::onCommonSetup);

        MinecraftForge.EVENT_BUS.addListener(this::onAddReloadListeners);
        MinecraftForge.EVENT_BUS.register(ServerPhysicsWorldManager.INSTANCE);
        MinecraftForge.EVENT_BUS.register(PhysicsDebugService.INSTANCE);
        MinecraftForge.EVENT_BUS.register(WeaponRecoilEventHandler.INSTANCE);
        MinecraftForge.EVENT_BUS.register(VehiclePickupEventHandler.INSTANCE);

        LOGGER.info("[YWZJ-Physic-Rebuild] Initialized (strict Opt-in isolation mode).");
    }

    private void onCommonSetup(FMLCommonSetupEvent event) {
        event.enqueueWork(() -> {
            YwzjPhysNetwork.register();
            VehicleBfArmorAdapter.initExtensions();
        });
    }

    private void onAddReloadListeners(AddReloadListenerEvent event) {
        // The Forge gameplay bus is still shut down during common setup.
        // Collect registrations when constructing the server's data reload listeners.
        RegisterYwzjPhysicsEvent registrations = new RegisterYwzjPhysicsEvent();
        MinecraftForge.EVENT_BUS.post(registrations);
        YwzjPhysicsRegistry.applyProgrammaticRegistrations(registrations);
        LOGGER.info("[YWZJ-Physic-Rebuild] Registered {} programmatic opt-in vehicles and {} opt-in namespaces.",
                YwzjPhysicsRegistry.programmaticOptInCount(), YwzjPhysicsRegistry.optInNamespaceCount());
        event.addListener(TrackedPhysicsDataManager.INSTANCE);
        event.addListener((ResourceManagerReloadListener) (ResourceManager rm) -> {
            BallisticShellRegistry.reload(rm);
            VehicleArmorRegistry.reload(rm);
        });
    }
}
