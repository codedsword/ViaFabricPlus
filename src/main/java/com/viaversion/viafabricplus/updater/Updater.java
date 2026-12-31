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

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;
import net.fabricmc.loader.api.metadata.CustomValue;
import net.fabricmc.loader.api.metadata.ModMetadata;
import net.fabricmc.loader.api.metadata.version.VersionPredicate;

/** Finds, builds and installs the newest ViaFabricPlus source for the running Minecraft version. */
final class Updater {
    private static final String REPO = "ViaVersion/ViaFabricPlus";
    private static final String API = "https://api.github.com/repos/" + REPO;

    /** Updates are upstream's source plus this package from the fork, otherwise the first update would remove the updater. */
    private static final String FORK = "codedsword/ViaFabricPlus";
    private static final String PACKAGE = "src/main/java/com/viaversion/viafabricplus/updater";
    private static final String ENTRYPOINT = "com.viaversion.viafabricplus.updater.UpdaterMod";

    /** Our builds carry the commit in the version, upstream's in "vfp:implVersion" (git-viafabricplus-5.0.3:a26a5d1d). */
    private static final Pattern COMMIT = Pattern.compile("[+:]([0-9a-f]{7,40})$");

    private static final HttpClient HTTP = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NORMAL)
        .connectTimeout(Duration.ofSeconds(15))
        .build();

    /**
     * @param branch the branch of the running Minecraft version, named the same upstream and in the fork
     * @param commits how many commits the installed version is behind, or -1 if unknown
     */
    record Update(String branch, String sha, String version, int commits) {
        String stampedVersion() {
            return version + "+" + sha.substring(0, 12);
        }
    }

    /** @return the update, or null if the newest usable source is already installed */
    static Update check(ModMetadata installed) throws IOException, InterruptedException, VersionParsingException {
        Version minecraft = version("minecraft");
        String branch = "ver/" + minecraft.getFriendlyString();
        String sha = headOf(branch);
        if (sha == null) { // 26.4.1 is developed on ver/26.4
            branch = branch.substring(0, Math.max(branch.lastIndexOf('.'), 0));
            sha = branch.isEmpty() ? null : headOf(branch);
        }
        if (sha == null) {
            return null;
        }

        String current = installed.getVersion().getFriendlyString();
        CustomValue impl = installed.getCustomValue("vfp:implVersion");
        String commit = commitOf(current, impl == null ? "" : impl.getAsString());
        if (commit != null && sha.startsWith(commit)) {
            return null;
        }

        Properties properties = new Properties();
        String raw = "https://raw.githubusercontent.com/" + REPO + "/" + sha + "/";
        properties.load(new java.io.StringReader(ok(get(raw + "gradle.properties", "*/*"))));
        String target = targetMinecraft(properties);
        if (target == null) {
            target = catalogMinecraft(ok(get(raw + "gradle/libs.versions.toml", "*/*")));
        }
        if (!VersionPredicate.parse(target).test(minecraft)) {
            return null; // the branch moved on, e.g. to 26.4.1 while this is 26.4
        }

        // page=2 leaves out the file diffs, which are only sent with the first page
        HttpResponse<String> compare = get(API + "/compare/" + (commit == null ? current : commit) + "..." + sha + "?per_page=1&page=2",
            "application/vnd.github+json");
        int behind = compare.statusCode() == 404 ? -1 : JsonParser.parseString(ok(compare)).getAsJsonObject().get("ahead_by").getAsInt();
        return behind == 0 ? null : new Update(branch, sha, properties.getProperty("project_version"), behind);
    }

    static String commitOf(String version, String implVersion) {
        for (String candidate : List.of(version, implVersion)) {
            Matcher matcher = COMMIT.matcher(candidate);
            if (matcher.find()) {
                return matcher.group(1);
            }
        }
        return null;
    }

    static String targetMinecraft(Properties gradle) {
        String range = gradle.getProperty("supported_minecraft_versions", "").trim();
        return range.isEmpty() ? gradle.getProperty("minecraft_version") : range;
    }

    static String catalogMinecraft(String toml) throws IOException {
        Matcher matcher = Pattern.compile("(?m)^minecraft\\s*=\\s*\"([^\"]+)\"").matcher(toml);
        if (!matcher.find()) {
            throw new IOException("Cannot tell which Minecraft version the newest source is for");
        }
        return matcher.group(1);
    }

    static void buildAndInstall(Update update, Path installed, Path log) throws Exception {
        // /tmp is often RAM and the build needs about 1 GB, /var/tmp is on disk
        Path diskTemp = Path.of("/var/tmp");
        Path work = Files.isWritable(diskTemp)
            ? Files.createTempDirectory(diskTemp, "vfp-update")
            : Files.createTempDirectory("vfp-update");
        Thread cleanup = new Thread(() -> delete(work));
        Runtime.getRuntime().addShutdownHook(cleanup);
        try {
            Path built = build(update, work, log);
            verify(built);
            install(built, installed);
        } finally {
            delete(work);
        }
    }

    private static Path build(Update update, Path work, Path log) throws Exception {
        Path source = work.resolve("src");
        download(REPO, update.sha(), source);
        Path fork = work.resolve("fork");
        download(FORK, "refs/heads/" + update.branch(), fork);
        addUpdater(source, fork);

        // Starting the wrapper jar directly works on every OS without a shell or git
        Process gradle = new ProcessBuilder(java(),
            "-cp", source.resolve("gradle/wrapper/gradle-wrapper.jar").toString(), "org.gradle.wrapper.GradleWrapperMain",
            "-g", work.resolve("gradle").toString(), "--no-daemon", "--console=plain",
            "-Dorg.gradle.jvmargs=-Xmx2G", "-Pproject_version=" + update.stampedVersion(), "assemble")
            .directory(source.toFile())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .start();
        Thread killer = new Thread(() -> kill(gradle));
        Runtime.getRuntime().addShutdownHook(killer);
        try {
            if (!gradle.waitFor(30, TimeUnit.MINUTES)) {
                throw new IOException("Build took longer than 30 minutes");
            }
        } finally {
            kill(gradle);
        }
        if (gradle.exitValue() != 0) {
            throw new IOException("Build failed with exit code " + gradle.exitValue());
        }

        try (Stream<Path> jars = Files.list(source.resolve("build/libs"))) {
            return jars.filter(jar -> jar.toString().endsWith(update.stampedVersion() + ".jar")).findFirst()
                .orElseThrow(() -> new IOException("Build produced no mod jar"));
        }
    }

    private static void download(String repo, String ref, Path target) throws IOException, InterruptedException {
        HttpResponse<InputStream> zip = HTTP.send(
            HttpRequest.newBuilder(URI.create("https://codeload.github.com/" + repo + "/zip/" + ref)).build(),
            HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = zip.body()) {
            if (zip.statusCode() != 200) {
                throw new IOException("Download of " + repo + " " + ref + " failed: HTTP " + zip.statusCode());
            }
            unzip(body, target);
        }
    }

    static void addUpdater(Path source, Path fork) throws IOException {
        Files.createDirectories(source.resolve(PACKAGE));
        try (Stream<Path> files = Files.list(fork.resolve(PACKAGE))) {
            for (Path file : files.toList()) {
                Files.copy(file, source.resolve(PACKAGE).resolve(file.getFileName()), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }

        Path modJson = source.resolve("src/main/resources/fabric.mod.json");
        String[] parts = Files.readString(modJson).split("\"entrypoints\": \\{", -1);
        if (parts.length != 2 || parts[1].contains("\"client\": [")) { // verify() needs our entrypoint, so do not guess
            throw new IOException("Upstream changed its entrypoints, the updater needs to be adapted");
        }
        Files.writeString(modJson, parts[0] + "\"entrypoints\": {\n    \"client\": [\n      \"" + ENTRYPOINT + "\"\n    ]," + parts[1]);
    }

    static void unzip(InputStream in, Path target) throws IOException {
        try (ZipInputStream zip = new ZipInputStream(in)) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                String name = entry.getName().substring(entry.getName().indexOf('/') + 1); // drop "ViaFabricPlus-<sha>/"
                Path file = target.resolve(name).normalize();
                if (!file.startsWith(target)) {
                    throw new IOException("Unsafe path in source zip: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(file);
                } else {
                    Files.createDirectories(file.getParent());
                    Files.copy(zip, file);
                }
            }
        }
    }

    /** A jar that does not fit would stop the game from starting, so it must never reach the mods folder. */
    private static void verify(Path jar) throws IOException, VersionParsingException {
        JsonObject mod;
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry("fabric.mod.json");
            if (entry == null) {
                throw new IOException("Built jar is not a Fabric mod");
            }
            mod = JsonParser.parseString(new String(zip.getInputStream(entry).readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
        }
        if (!mod.get("id").getAsString().equals("viafabricplus")) {
            throw new IOException("Built jar is not ViaFabricPlus");
        }
        if (!mod.getAsJsonObject("entrypoints").toString().contains(ENTRYPOINT)) {
            throw new IOException("Built jar has no updater");
        }
        JsonObject depends = mod.getAsJsonObject("depends");
        for (String id : List.of("minecraft", "java", "fabricloader")) {
            if (depends.has(id) && !matches(depends.get(id), version(id))) {
                throw new IOException("Newest ViaFabricPlus needs " + id + " " + depends.get(id) + ", this is " + version(id));
            }
        }
    }

    static boolean matches(JsonElement range, Version version) throws VersionParsingException {
        List<String> anyOf = new ArrayList<>();
        if (range instanceof JsonArray array) {
            array.forEach(e -> anyOf.add(e.getAsString()));
        } else {
            anyOf.add(range.getAsString());
        }
        return VersionPredicate.parse(anyOf).stream().anyMatch(predicate -> predicate.test(version));
    }

    /** Swaps when the game exits: until then it may still load classes from the installed jar. */
    private static void install(Path built, Path installed) throws IOException {
        Path target = installed.resolveSibling(built.getFileName());
        Path staged = installed.resolveSibling(built.getFileName() + ".new"); // Fabric only loads *.jar
        byte[] swapClass;
        try (InputStream in = Swap.class.getResourceAsStream("Swap.class")) {
            swapClass = in.readAllBytes();
        }
        Files.copy(built, staged, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                Swap.swap(installed, staged, target);
            } catch (IOException locked) { // Windows locks loaded jars until the process is gone
                try { // run the helper from a copy, or it would lock the very jar it has to move
                    Path classes = Files.createTempDirectory("vfp-swap");
                    Path copy = classes.resolve(Swap.class.getName().replace('.', '/') + ".class");
                    Files.createDirectories(copy.getParent());
                    Files.write(copy, swapClass);
                    new ProcessBuilder(java(), "-cp", classes.toString(), Swap.class.getName(),
                        Long.toString(ProcessHandle.current().pid()), installed.toString(), staged.toString(), target.toString())
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
                } catch (IOException e) {
                    e.printStackTrace(); // loggers may already be shut down
                }
            }
        }));
    }

    private static String headOf(String branch) throws IOException, InterruptedException {
        HttpResponse<String> response = get(API + "/commits/" + branch, "application/vnd.github.sha");
        return response.statusCode() == 422 || response.statusCode() == 404 ? null : ok(response).trim();
    }

    private static HttpResponse<String> get(String url, String accept) throws IOException, InterruptedException {
        return HTTP.send(HttpRequest.newBuilder(URI.create(url)).header("Accept", accept).timeout(Duration.ofSeconds(30)).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private static String ok(HttpResponse<String> response) throws IOException {
        if (response.statusCode() != 200) {
            throw new IOException(response.uri() + " returned HTTP " + response.statusCode());
        }
        return response.body();
    }

    private static Version version(String id) {
        return FabricLoader.getInstance().getModContainer(id).map(ModContainer::getMetadata).orElseThrow().getVersion();
    }

    private static String java() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    private static void kill(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }

    private static void delete(Path directory) {
        for (int attempt = 0; attempt < 5 && Files.exists(directory); attempt++) { // a killed build may still be writing
            try (Stream<Path> files = Files.walk(directory)) {
                files.sorted(java.util.Comparator.reverseOrder()).forEach(file -> file.toFile().delete());
                Thread.sleep(attempt * 200L);
            } catch (IOException | java.io.UncheckedIOException e) {
                // retried
            } catch (InterruptedException e) {
                return;
            }
        }
    }
}
