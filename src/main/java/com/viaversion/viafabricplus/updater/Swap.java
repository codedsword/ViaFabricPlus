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
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Replaces the installed jar. Also runs alone in its own process, where only the JDK is available. */
final class Swap {
    /** Moves installed to backup and replacement to target, or changes nothing. */
    static void swap(Path installed, Path backup, Path replacement, Path target) throws IOException {
        Files.move(installed, backup, StandardCopyOption.REPLACE_EXISTING);
        try {
            Files.move(replacement, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Files.move(backup, installed);
            throw e;
        }
    }

    /** Only call while the game shuts down: until then it may still load classes from the installed jar. */
    static void onExit(Path installed, Path backup, Path replacement, Path target) {
        try {
            swap(installed, backup, replacement, target);
        } catch (IOException locked) { // Windows locks loaded jars until the process is gone
            try (InputStream self = Swap.class.getResourceAsStream("Swap.class")) {
                // run the helper from a copy, or it would lock the very jar it has to move
                Path classes = Files.createTempDirectory("vfp-swap");
                Path copy = classes.resolve(Swap.class.getName().replace('.', '/') + ".class");
                Files.createDirectories(copy.getParent());
                Files.copy(self, copy);
                new ProcessBuilder(java(), "-cp", classes.toString(), Swap.class.getName(), Long.toString(ProcessHandle.current().pid()),
                    installed.toString(), backup.toString(), replacement.toString(), target.toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            } catch (IOException e) {
                e.printStackTrace(); // loggers may already be shut down
            }
        }
    }

    static String java() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    /** Arguments: game pid, then those of swap. */
    public static void main(String[] args) throws Exception {
        ProcessHandle.of(Long.parseLong(args[0])).ifPresent(game -> game.onExit().join());
        for (int attempt = 0; ; attempt++) {
            try {
                swap(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]), Path.of(args[4]));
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
