package com.abi.ae2telegramnotify.handler;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CraftingCompletionHandlerTest {

    @Test
    void wildcardItemFiltersWork() {
        assertTrue(CraftingCompletionHandler.shouldNotifyItem("ae2:logic_processor", List.of(), List.of()));
        assertFalse(CraftingCompletionHandler.shouldNotifyItem("ae2:fluix_glass_cable", List.of(), List.of("ae2:*_cable")));
        assertTrue(CraftingCompletionHandler.shouldNotifyItem("ae2:logic_processor", List.of(), List.of("ae2:*_cable")));

        assertTrue(CraftingCompletionHandler.shouldNotifyItem("gtceu:steel_ingot", List.of("gtceu:*"), List.of()));
        assertFalse(CraftingCompletionHandler.shouldNotifyItem("minecraft:stone", List.of("gtceu:*"), List.of()));
        assertFalse(CraftingCompletionHandler.shouldNotifyItem("gtceu:iron_ingot", List.of("gtceu:*"), List.of("gtceu:iron_ingot")));
    }

    @Test
    void fakePlayerNameDetection() {
        assertTrue(CraftingCompletionHandler.isLikelyFakePlayerName("[Minecraft]"));
        assertTrue(CraftingCompletionHandler.isLikelyFakePlayerName("[Deployer]"));
        assertFalse(CraftingCompletionHandler.isLikelyFakePlayerName("Abi"));
        assertFalse(CraftingCompletionHandler.isLikelyFakePlayerName(""));
    }
}
