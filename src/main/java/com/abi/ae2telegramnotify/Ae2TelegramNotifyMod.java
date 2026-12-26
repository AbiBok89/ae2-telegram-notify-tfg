package com.abi.ae2telegramnotify;

import com.abi.ae2telegramnotify.command.NotifyCommands;
import com.abi.ae2telegramnotify.handler.CraftingCompletionHandler;
import com.abi.ae2telegramnotify.handler.CraftingDashboardManager;
import com.abi.ae2telegramnotify.handler.CraftingStuckWatchdog;
import com.abi.ae2telegramnotify.storage.PlayerTelegramStore;
import com.abi.ae2telegramnotify.telegram.ServerRussianLocalizer;
import com.abi.ae2telegramnotify.telegram.TelegramBotPollingService;
import com.abi.ae2telegramnotify.telegram.TelegramClient;
import com.abi.ae2telegramnotify.telegram.TelegramMessageFormatter;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStartingEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Mod(Ae2TelegramNotifyMod.MOD_ID)
public class Ae2TelegramNotifyMod {
    public static final String MOD_ID = "ae2telegramnotify";
    private static final Logger LOGGER = LoggerFactory.getLogger(Ae2TelegramNotifyMod.class);

    public Ae2TelegramNotifyMod() {
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, Config.SPEC);

        MinecraftForge.EVENT_BUS.addListener(this::onRegisterCommands);
        MinecraftForge.EVENT_BUS.addListener(this::onServerStarting);
        MinecraftForge.EVENT_BUS.addListener(this::onServerStopping);
        MinecraftForge.EVENT_BUS.addListener(this::onServerTick);
        MinecraftForge.EVENT_BUS.addListener(this::onPlayerLoggedIn);

        LOGGER.info("AE2 Telegram Notify (Forge 1.20.1) initialized");
    }

    private void onRegisterCommands(RegisterCommandsEvent event) {
        NotifyCommands.register(event.getDispatcher());
    }

    private void onServerStarting(ServerStartingEvent event) {
        Config.syncApiKey();
        PlayerTelegramStore store = PlayerTelegramStore.getInstance();
        store.load();
        CraftingDashboardManager.loadState(store);
        CraftingStuckWatchdog.loadState(store);
        long savedOffset = store.loadUpdateOffset();
        if (savedOffset > 0) {
            TelegramClient.setLastUpdateOffset(savedOffset);
        }
        if (TelegramMessageFormatter.isRussian(Config.LANGUAGE.get())) {
            ServerRussianLocalizer.loadAsync();
        }
    }

    private void onServerStopping(ServerStoppingEvent event) {
        CraftingCompletionHandler.shutdownBatcher();
        CraftingStuckWatchdog.clearAll();
        CraftingDashboardManager.clearRuntime();
        TelegramBotPollingService.reset();
        ServerRussianLocalizer.clear();
        PlayerTelegramStore store = PlayerTelegramStore.getInstance();
        store.saveUpdateOffset(TelegramClient.getLastUpdateOffset());
        store.saveIfDirty();
        TelegramClient.shutdown();
    }

    private void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.END) {
            CraftingDashboardManager.onServerTick(event.getServer());
            TelegramBotPollingService.onServerTick(event.getServer());
        }
    }

    private void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            PlayerTelegramStore.getInstance().updateKnownName(
                    player.getUUID(),
                    player.getGameProfile().getName()
            );
        }
    }
}
