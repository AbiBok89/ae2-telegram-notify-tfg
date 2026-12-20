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
 * Loads Russian translations (assets/{modid}/lang/ru_ru.json) from installed mod JARs,
 * resourcepacks, and config/ae2telegramnotify-lang/*.json on a dedicated server so Telegram
 * notifications display localized Russian item names instead of English fallback strings.
 */
public final class ServerRussianLocalizer {
    private static final Logger LOGGER = LoggerFactory.getLogger(ServerRussianLocalizer.class);
    private static final Pattern FORMAT_PLACEHOLDER = Pattern.compile("%(?:(\\d+)\\$)?s");

    private static volatile Map<String, String> translations = Map.of();

    private ServerRussianLocalizer() {
    }

    public static void loadAsync() {
        CompletableFuture.runAsync(ServerRussianLocalizer::loadNow);
    }

    public static void loadNow() {
        long start = System.currentTimeMillis();
        Map<String, String> loaded = new HashMap<>(16384);
        int sources = 0;

        try {
            Path modsDir = FMLPaths.MODSDIR.get();
            sources += loadFromArchiveDir(modsDir, ".jar", loaded);

            Path gameDir = FMLPaths.GAMEDIR.get();
            sources += loadFromArchiveDir(gameDir.resolve("resourcepacks"), ".zip", loaded);

            Path customLangDir = FMLPaths.CONFIGDIR.get().resolve("ae2telegramnotify-lang");
            sources += loadFromJsonDir(customLangDir, loaded);
        } catch (Throwable t) {
            LOGGER.warn("Failed to load server-side Russian translations: {}", t.getMessage());
        }

        translations = loaded.isEmpty() ? Map.of() : Map.copyOf(loaded);
        LOGGER.info("Loaded {} Russian translation keys from {} sources in {} ms",
                translations.size(), sources, System.currentTimeMillis() - start);
    }

    public static void clear() {
        translations = Map.of();
    }

    public static int size() {
        return translations.size();
    }

    public static String localize(@Nullable Component component, @Nullable String language) {
        if (component == null) {
            return "";
        }
        if (!TelegramMessageFormatter.isRussian(language)) {
            return component.getString();
        }
        Map<String, String> dict = translations;
        if (dict.isEmpty()) {
            return component.getString();
        }
        try {
            String rendered = renderComponent(component, dict);
            return rendered.isBlank() ? component.getString() : rendered;
        } catch (Exception e) {
            return component.getString();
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
                sb.append(component.copy().withStyle(component.getStyle()).getString());
                return sb.toString();
            }
        } else {
            // Render only own contents without duplicating siblings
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

    private static int loadFromArchiveDir(Path dir, String extension, Map<String, String> target) {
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
                loadedFiles += readArchiveRuLang(archive, target);
            }
        } catch (IOException e) {
            LOGGER.debug("Failed to list archive directory {}: {}", dir, e.getMessage());
        }
        return loadedFiles;
    }

    static int readArchiveRuLang(Path archivePath, Map<String, String> target) {
        int count = 0;
        try (ZipFile zip = new ZipFile(archivePath.toFile(), StandardCharsets.UTF_8)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName().replace('\\', '/').toLowerCase(Locale.ROOT);
                if (name.startsWith("assets/") && name.endsWith("/lang/ru_ru.json")) {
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
                    .filter(p -> Files.isRegularFile(p) && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            for (Path file : files) {
                try (InputStream in = Files.newInputStream(file)) {
                    parseJsonInto(in, target);
                    count++;
                } catch (Exception e) {
                    LOGGER.debug("Skipping invalid JSON lang file {}: {}", file, e.getMessage());
                }
            }
        } catch (IOException e) {
            LOGGER.debug("Failed to list custom lang directory {}: {}", dir, e.getMessage());
        }
        return count;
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
