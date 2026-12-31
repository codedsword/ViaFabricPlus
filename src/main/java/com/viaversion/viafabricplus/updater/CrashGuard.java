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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.metadata.ModOrigin;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;

/**
 * Upstream's newest source can build and still crash the game, for example when a snapshot dependency moved on.
 * The replaced jar is called .rollback until the game has started once, and is put back if it crashes before that.
 */
public final class CrashGuard implements PreLaunchEntrypoint {
    private static final String ROLLBACK = "ViaFabricPlus.jar.rollback";
    private static volatile boolean started;

    @Override
    public void onPreLaunch() {
        Path installed = installedJar();
        if (installed == null || !Files.exists(installed.resolveSibling(ROLLBACK))) {
            return;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (!started) {
                System.err.println("The updated ViaFabricPlus crashed on startup, restoring the previous version");
                Swap.onExit(installed, failed(installed, installed.getFileName().toString()),
                    installed.resolveSibling(ROLLBACK), installed.resolveSibling("ViaFabricPlus.jar"));
            }
        }));
    }

    /** The game has loaded, or the player closed it: either way it did not crash on startup. */
    static void started(Path installed) {
        if (started) {
            return;
        }
        started = true;
        Path rollback = installed.resolveSibling(ROLLBACK);
        if (Files.exists(rollback)) {
            try {
                Files.move(rollback, installed.resolveSibling("ViaFabricPlus.jar.old"), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
    }

    static Path rollback(Path installed) {
        return installed.resolveSibling(ROLLBACK);
    }

    static Path failed(Path installed, String jar) {
        return installed.resolveSibling(jar + ".failed");
    }

    /** @return the jar in the mods folder, or null in a development environment or if bundled by another mod */
    static Path installedJar() {
        ModOrigin origin = FabricLoader.getInstance().getModContainer("viafabricplus").orElseThrow().getOrigin();
        return origin.getKind() == ModOrigin.Kind.PATH && Files.isRegularFile(origin.getPaths().getFirst()) ? origin.getPaths().getFirst() : null;
    }
}
