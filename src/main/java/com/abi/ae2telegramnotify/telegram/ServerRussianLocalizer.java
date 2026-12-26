package com.abi.ae2telegramnotify.telegram;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraftforge.fml.loading.FMLPaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Loads Russian translations (and English fallbacks for mods like KubeJS) from:
 * - mods/*.jar
 * - resourcepacks/*.zip and unpacked resourcepacks/<name>/assets/
 * - kubejs/assets/
 * - config/ae2telegramnotify-lang/*.json (highest priority)
 *
 * This lets a dedicated server display localized item names in Telegram without client mods.
 */
public final class ServerRussianLocalizer {
    private static final Logger LOGGER = LoggerFactory.getLogger(ServerRussianLocalizer.class);
    private static final Pattern FORMAT_PLACEHOLDER = Pattern.compile("%(?:(\\d+)\\$)?s");
    private static final Pattern RAW_LANG_KEY = Pattern.compile("^(?:item|block|fluid|entity|gas|material|gtceu|tfc)\\.[a-z0-9_.-]+$");

    private static volatile int ruKeyCount = 0;
    private static volatile int enKeyCount = 0;
    private static volatile Map<String, String> translations = Map.of();

    private ServerRussianLocalizer() {
    }

    public static void loadAsync() {
        CompletableFuture.runAsync(ServerRussianLocalizer::loadNow);
    }

    public static void loadNow() {
        long start = System.currentTimeMillis();
        Map<String, String> loaded = new HashMap<>(32768);
        int enSources = 0;
        int ruSources = 0;

        try {
            Path modsDir = FMLPaths.MODSDIR.get();
            Path gameDir = FMLPaths.GAMEDIR.get();
            Path resourcePacksDir = gameDir.resolve("resourcepacks");
            Path kubejsAssetsDir = gameDir.resolve("kubejs").resolve("assets");
            Path customLangDir = FMLPaths.CONFIGDIR.get().resolve("ae2telegramnotify-lang");

            // 1) Base English fallback (prevents raw keys like block.kubejs.solid_aluminium_casing)
            enSources += loadFromArchiveDir(modsDir, ".jar", "/lang/en_us.json", loaded);
            enSources += loadFromResourcePacksDir(resourcePacksDir, "/lang/en_us.json", loaded);
            enSources += loadFromAssetsDir(kubejsAssetsDir, "en_us.json", loaded);
            enSources += loadSpecificJsonFile(customLangDir.resolve("en_us.json"), loaded);
            int enSize = loaded.size();

            // 2) Russian translations (override English wherever available)
            Map<String, String> ruOnly = new HashMap<>(16384);
            ruSources += loadFromArchiveDir(modsDir, ".jar", "/lang/ru_ru.json", ruOnly);
            ruSources += loadFromResourcePacksDir(resourcePacksDir, "/lang/ru_ru.json", ruOnly);
            ruSources += loadFromAssetsDir(kubejsAssetsDir, "ru_ru.json", ruOnly);
            ruSources += loadFromJsonDir(customLangDir, ruOnly);
            loaded.putAll(ruOnly);
            enKeyCount = enSize;
            ruKeyCount = ruOnly.size();
        } catch (Throwable t) {
            LOGGER.warn("Failed to load server-side Russian translations: {}", t.getMessage());
        }

        translations = loaded.isEmpty() ? Map.of() : Map.copyOf(loaded);
        LOGGER.info("Loaded {} translation keys ({} ru keys / {} sources, {} en fallback keys / {} sources) in {} ms",
                translations.size(), ruKeyCount, ruSources, enKeyCount, enSources, System.currentTimeMillis() - start);
    }

    public static void clear() {
        translations = Map.of();
        ruKeyCount = 0;
        enKeyCount = 0;
    }

    public static int getRuKeyCount() {
        return ruKeyCount;
    }

    public static int getEnKeyCount() {
        return enKeyCount;
    }

    public static int size() {
        return translations.size();
    }

    public static String localize(@Nullable Component component, @Nullable String language) {
        if (component == null) {
            return "";
        }
        Map<String, String> dict = translations;
        if (!TelegramMessageFormatter.isRussian(language)) {
            return humanizeRawKey(component.getString());
        }
        if (dict.isEmpty()) {
            return humanizeRawKey(component.getString());
        }
        try {
            String rendered = renderComponent(component, dict);
            if (rendered.isBlank()) {
                return humanizeRawKey(component.getString());
            }
            return humanizeRawKey(rendered);
        } catch (Exception e) {
            return humanizeRawKey(component.getString());
        }
    }

    private static String renderComponent(Component component, Map<String, String> dict) {
        StringBuilder sb = new StringBuilder();
        if (component.getContents() instanceof TranslatableContents translatable) {
            String key = translatable.getKey();
            Object[] rawArgs = translatable.getArgs();
            Object[] resolvedArgs = new Object[rawArgs.length];
            for (int i = 0; i < rawArgs.length; i++) {
                if (rawArgs[i] instanceof Component argComp) {
                    resolvedArgs[i] = renderComponent(argComp, dict);
                } else {
                    resolvedArgs[i] = rawArgs[i] != null ? String.valueOf(rawArgs[i]) : "";
                }
            }
            String template = dict.get(key);
            if (template != null) {
                sb.append(formatTemplate(template, resolvedArgs));
            } else if (translatable.getFallback() != null) {
                sb.append(formatTemplate(translatable.getFallback(), resolvedArgs));
            } else {
                sb.append(humanizeRawKey(key));
            }
        } else {
            component.getContents().visit(part -> {
                sb.append(part);
                return java.util.Optional.empty();
            });
        }

        for (Component sibling : component.getSiblings()) {
            sb.append(renderComponent(sibling, dict));
        }
        return sb.toString();
    }

    static String humanizeRawKey(@Nullable String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String trimmed = text.trim();
        if (!RAW_LANG_KEY.matcher(trimmed).matches()) {
            return text;
        }
        int lastDot = trimmed.lastIndexOf('.');
        String tail = lastDot >= 0 ? trimmed.substring(lastDot + 1) : trimmed;
        if (tail.isBlank()) {
            return text;
        }
        String[] words = tail.split("_+");
        StringBuilder sb = new StringBuilder(tail.length());
        for (String w : words) {
            if (w.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(Character.toUpperCase(w.charAt(0)));
            if (w.length() > 1) {
                sb.append(w.substring(1));
            }
        }
        return sb.length() > 0 ? sb.toString() : text;
    }

    public static String formatTemplate(String template, Object[] args) {
        if (args == null || args.length == 0 || template.indexOf('%') < 0) {
            return template.replace("%%", "%");
        }
        Matcher matcher = FORMAT_PLACEHOLDER.matcher(template);
        StringBuilder sb = new StringBuilder(template.length() + 16);
        int sequentialIdx = 0;
        while (matcher.find()) {
            String posGroup = matcher.group(1);
            int idx;
            if (posGroup != null) {
                try {
                    idx = Integer.parseInt(posGroup) - 1;
                } catch (NumberFormatException e) {
                    idx = -1;
                }
            } else {
                idx = sequentialIdx++;
            }
            String replacement = (idx >= 0 && idx < args.length && args[idx] != null)
                    ? String.valueOf(args[idx])
                    : "";
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        return sb.toString().replace("%%", "%");
    }

    private static int loadFromResourcePacksDir(Path resourcePacksDir, String suffix, Map<String, String> target) {
        if (!Files.isDirectory(resourcePacksDir)) {
            return 0;
        }
        int count = loadFromArchiveDir(resourcePacksDir, ".zip", suffix, target);
        String targetFileName = suffix.substring(suffix.lastIndexOf('/') + 1);
        try (Stream<Path> stream = Files.list(resourcePacksDir)) {
            var dirs = stream
                    .filter(Files::isDirectory)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            for (Path packDir : dirs) {
                count += loadFromAssetsDir(packDir.resolve("assets"), targetFileName, target);
            }
        } catch (IOException e) {
            LOGGER.debug("Failed to list resourcepacks directory {}: {}", resourcePacksDir, e.getMessage());
        }
        return count;
    }

    static int loadFromAssetsDir(Path assetsDir, String langFileName, Map<String, String> target) {
        if (!Files.isDirectory(assetsDir)) {
            return 0;
        }
        int count = 0;
        String wantedLower = langFileName.toLowerCase(Locale.ROOT);
        try (Stream<Path> namespaces = Files.list(assetsDir)) {
            var nsList = namespaces
                    .filter(Files::isDirectory)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            for (Path nsDir : nsList) {
                Path langDir = nsDir.resolve("lang");
                if (!Files.isDirectory(langDir)) {
                    continue;
                }
                try (Stream<Path> langFiles = Files.list(langDir)) {
                    var matching = langFiles
                            .filter(p -> Files.isRegularFile(p)
                                    && p.getFileName().toString().toLowerCase(Locale.ROOT).equals(wantedLower))
                            .toList();
                    for (Path file : matching) {
                        count += loadSpecificJsonFile(file, target);
                    }
                } catch (IOException ignored) {
                }
            }
        } catch (IOException e) {
            LOGGER.debug("Failed to list assets directory {}: {}", assetsDir, e.getMessage());
        }
        return count;
    }

    private static int loadFromArchiveDir(Path dir, String extension, String entrySuffix, Map<String, String> target) {
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        int loadedFiles = 0;
        try (Stream<Path> stream = Files.list(dir)) {
            var archives = stream
                    .filter(p -> Files.isRegularFile(p) && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(extension))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            for (Path archive : archives) {
                loadedFiles += readArchiveLang(archive, entrySuffix, target);
            }
        } catch (IOException e) {
            LOGGER.debug("Failed to list archive directory {}: {}", dir, e.getMessage());
        }
        return loadedFiles;
    }

    static int readArchiveRuLang(Path archivePath, Map<String, String> target) {
        return readArchiveLang(archivePath, "/lang/ru_ru.json", target);
    }

    static int readArchiveLang(Path archivePath, String entrySuffix, Map<String, String> target) {
        int count = 0;
        String suffixLower = entrySuffix.toLowerCase(Locale.ROOT);
        try (ZipFile zip = new ZipFile(archivePath.toFile(), StandardCharsets.UTF_8)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName().replace('\\', '/').toLowerCase(Locale.ROOT);
                if (name.startsWith("assets/") && name.endsWith(suffixLower)) {
                    try (InputStream in = zip.getInputStream(entry)) {
                        parseJsonInto(in, target);
                        count++;
                    } catch (Exception e) {
                        LOGGER.debug("Skipping invalid lang entry {} in {}: {}", entry.getName(), archivePath.getFileName(), e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.debug("Skipping unreadable archive {}: {}", archivePath.getFileName(), e.getMessage());
        }
        return count;
    }

    private static int loadFromJsonDir(Path dir, Map<String, String> target) {
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        int count = 0;
        try (Stream<Path> stream = Files.list(dir)) {
            var files = stream
                    .filter(p -> Files.isRegularFile(p)
                            && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json")
                            && !p.getFileName().toString().equalsIgnoreCase("en_us.json"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            for (Path file : files) {
                count += loadSpecificJsonFile(file, target);
            }
        } catch (IOException e) {
            LOGGER.debug("Failed to list custom lang directory {}: {}", dir, e.getMessage());
        }
        return count;
    }

    private static int loadSpecificJsonFile(Path file, Map<String, String> target) {
        if (!Files.isRegularFile(file)) {
            return 0;
        }
        try (InputStream in = Files.newInputStream(file)) {
            parseJsonInto(in, target);
            return 1;
        } catch (Exception e) {
            LOGGER.debug("Skipping invalid JSON lang file {}: {}", file, e.getMessage());
            return 0;
        }
    }

    static void parseJsonInto(InputStream in, Map<String, String> target) {
        try (InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
            JsonElement parsed = JsonParser.parseReader(reader);
            if (!parsed.isJsonObject()) {
                return;
            }
            JsonObject obj = parsed.getAsJsonObject();
            for (var entry : obj.entrySet()) {
                JsonElement val = entry.getValue();
                if (val != null && val.isJsonPrimitive() && val.getAsJsonPrimitive().isString()) {
                    target.put(entry.getKey(), val.getAsString());
                }
            }
        } catch (Exception ignored) {
        }
    }
}
