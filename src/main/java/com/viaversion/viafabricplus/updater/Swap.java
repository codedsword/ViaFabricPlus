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

/** Replaces the installed jar. Also runs as its own process, so it may only use the JDK. */
final class Swap {
    /** Keeps the replaced jar as ViaFabricPlus.jar.old: rename it back to undo an update. */
    static void swap(Path installed, Path staged, Path target) throws IOException {
        Path backup = installed.resolveSibling("ViaFabricPlus.jar.old");
        Files.move(installed, backup, StandardCopyOption.REPLACE_EXISTING);
        try {
            Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Files.move(backup, installed);
            throw e;
        }
    }

    /** Arguments: game pid, installed jar, staged jar, target jar. */
    public static void main(String[] args) throws Exception {
        ProcessHandle.of(Long.parseLong(args[0])).ifPresent(game -> game.onExit().join());
        for (int attempt = 0; ; attempt++) {
            try {
                swap(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]));
                return;
            } catch (IOException e) { // Windows may hold the lock a moment longer
                if (attempt == 50) {
                    throw e;
                }
                Thread.sleep(200);
            }
        }
    }
}
