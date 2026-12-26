package com.abi.ae2telegramnotify.mixin;

import appeng.api.networking.energy.IEnergyService;
import appeng.core.sync.packets.CraftingJobStatusPacket;
import appeng.crafting.execution.CraftingCpuLogic;
import appeng.crafting.execution.ExecutingCraftingJob;
import appeng.me.cluster.implementations.CraftingCPUCluster;
import appeng.me.service.CraftingService;
import com.abi.ae2telegramnotify.handler.CraftingCompletionHandler;
import com.abi.ae2telegramnotify.handler.CraftingDashboardManager;
import com.abi.ae2telegramnotify.handler.CraftingStuckWatchdog;
import com.abi.ae2telegramnotify.storage.PlayerTelegramStore;
import java.util.List;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = CraftingCpuLogic.class, remap = false)
public abstract class CraftingCpuLogicMixin {

    @Shadow
    @Final
    CraftingCPUCluster cluster;

    @Shadow
    private ExecutingCraftingJob job;

    @Unique
    private int ae2tg$watchdogTickCounter;

    @Inject(method = "tickCraftingLogic", at = @At("HEAD"))
    private void ae2tg$onTickCraftingLogic(
            IEnergyService energyService,
            CraftingService craftingService,
            CallbackInfo ci
    ) {
        if (this.job == null) {
            this.ae2tg$watchdogTickCounter = 0;
            return;
        }
        if (++this.ae2tg$watchdogTickCounter < CraftingStuckWatchdog.CHECK_INTERVAL_TICKS) {
            return;
        }
        this.ae2tg$watchdogTickCounter = 0;
        CraftingDashboardManager.observeCluster(this.cluster, this.job);
        CraftingStuckWatchdog.onJobTick(this.cluster, this.job);
    }

    @Inject(method = "notifyJobOwner", at = @At("HEAD"))
    private void ae2tg$onNotifyJobOwner(
            ExecutingCraftingJob job,
            CraftingJobStatusPacket.Status status,
            CallbackInfo ci
    ) {
        if (status == CraftingJobStatusPacket.Status.FINISHED) {
            List<PlayerTelegramStore.StuckAlertRef> stuckAlerts = CraftingStuckWatchdog.takeSentAlerts(job);
            CraftingCompletionHandler.handleJobStatus(this.cluster, job, false, stuckAlerts);
        } else if (status == CraftingJobStatusPacket.Status.CANCELLED) {
            List<PlayerTelegramStore.StuckAlertRef> stuckAlerts = CraftingStuckWatchdog.takeSentAlerts(job);
            CraftingCompletionHandler.handleJobStatus(this.cluster, job, true, stuckAlerts);
        }
    }
}
