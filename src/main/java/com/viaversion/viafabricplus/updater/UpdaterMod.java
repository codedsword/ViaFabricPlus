/*
 * This file is part of ViaFabricPlus - https://github.com/ViaVersion/ViaFabricPlus
 * Copyright (C) 2021-2027 the original authors
 *                         - Florian Reuth <git@florianreuth.de>
 *                         - RK_01/RaphiMC
 * Copyright (C) 2023-2027 ViaVersion and contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.viaversion.viafabricplus.updater;

import com.mojang.logging.LogUtils;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;

public final class UpdaterMod implements ClientModInitializer {
    private static final Logger LOGGER = LogUtils.getLogger();

    /** Shown the next time the player is on the title screen, so gameplay is never interrupted. */
    private volatile Function<Screen, Screen> pending;

    @Override
    public void onInitializeClient() {
        ModContainer vfp = FabricLoader.getInstance().getModContainer("viafabricplus").orElseThrow();
        Path installed = CrashGuard.installedJar();
        if (installed == null) {
            LOGGER.info("ViaFabricPlus is not a jar in the mods folder, not checking for updates");
            return;
        }

        ClientLifecycleEvents.CLIENT_STOPPING.register(mc -> CrashGuard.started(installed));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (Game.loading(mc)) {
                return;
            }
            CrashGuard.started(installed);
            Function<Screen, Screen> next = pending;
            if (next != null && Game.screen(mc) instanceof TitleScreen title) {
                pending = null;
                Game.setScreen(mc, next.apply(title));
            }
        });

        background(() -> {
            try {
                Updater.Update update = Updater.check(vfp.getMetadata());
                if (update == null) {
                    LOGGER.info("ViaFabricPlus is up to date");
                } else if (Files.exists(CrashGuard.failed(installed, update.jar()))) {
                    LOGGER.warn("Not offering ViaFabricPlus {}, it crashed on startup before. Delete {} to try again",
                        update.stampedVersion(), CrashGuard.failed(installed, update.jar()));
                } else {
                    pending = title -> askToUpdate(title, vfp, installed, update);
                }
            } catch (Exception e) {
                LOGGER.warn("Could not check for ViaFabricPlus updates", e);
            }
        });
    }

    private Screen askToUpdate(Screen title, ModContainer vfp, Path installed, Updater.Update update) {
        String commits = update.commits() < 0 ? "" : ", " + update.commits() + " new commit" + (update.commits() == 1 ? "" : "s");
        return new ConfirmScreen(yes -> {
            Game.setScreen(Minecraft.getInstance(), title);
            if (yes) {
                toast("Updating ViaFabricPlus", "Building it takes a few minutes, keep playing");
                background(() -> update(installed, update));
            }
        }, Component.literal("ViaFabricPlus update available"),
            Component.literal("Installed: " + vfp.getMetadata().getVersion().getFriendlyString()
                + "\nNewest source: " + update.version() + " (" + update.sha().substring(0, 7) + commits + ")"
                + "\n\nDownload the source from GitHub, build it and install it?"),
            Component.literal("Update"), Component.literal("Not now"));
    }

    private void update(Path installed, Updater.Update update) {
        Path log = FabricLoader.getInstance().getGameDir().resolve("logs/viafabricplus-autoupdater.log");
        try {
            Updater.buildAndInstall(update, installed, log);
            LOGGER.info("Built ViaFabricPlus {}, it replaces the old jar when the game closes", update.stampedVersion());
            toast("ViaFabricPlus updated", "Restart your game to use it");
            pending = title -> new ConfirmScreen(quit -> {
                if (quit) {
                    Minecraft.getInstance().stop();
                } else {
                    Game.setScreen(Minecraft.getInstance(), title);
                }
            }, Component.literal("ViaFabricPlus updated"),
                Component.literal("Restart your game to use " + update.stampedVersion() + "."),
                Component.literal("Quit game"), Component.literal("Later"));
        } catch (Exception e) {
            LOGGER.error("ViaFabricPlus update failed, the installed version was kept. Build log: {}", log, e);
            toast("ViaFabricPlus update failed", "Old version kept. See logs/" + log.getFileName());
        }
    }

    private static void background(Runnable task) {
        CompletableFuture.runAsync(task, r -> Thread.ofPlatform().daemon().name("ViaFabricPlus updater").start(r));
    }

    private static void toast(String title, String message) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> SystemToast.add(Game.toasts(mc), SystemToast.SystemToastId.PERIODIC_NOTIFICATION,
            Component.literal(title), Component.literal(message)));
    }
}
