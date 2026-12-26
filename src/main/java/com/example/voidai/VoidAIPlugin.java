package com.example.voidai;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionException;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

public final class VoidAIPlugin extends JavaPlugin {

    // Google resets daily quotas at midnight Pacific time.
    private static final ZoneId QUOTA_ZONE = ZoneId.of("America/Los_Angeles");
    private static final Component PREFIX = Component.text("[AI] ", NamedTextColor.AQUA);

    // All state below is only touched on the main server thread.
    private final Map<String, Long> cooldownUntil = new HashMap<>();
    private final Set<String> waiting = new HashSet<>();
    private LocalDate usageDay;
    private int usedToday;
    private GeminiClient gemini;
    private GeminiClient.Settings settings;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();
        loadUsage();
        gemini = new GeminiClient();
        // Paper 26.3 marks Bukkit-style commands (getCommand/onCommand) obsolete, so use a BasicCommand.
        registerCommand("ai", "Ask the server helper a question",
                (source, args) -> handleAi(source.getSender(), args));
        if (settings.apiKey().isEmpty()) {
            getLogger().warning("No API key. Set gemini.api-key in plugins/VoidAI/config.yml, then run /ai reload.");
        }
    }

    @Override
    public void onDisable() {
        if (gemini != null) {
            gemini.shutdown();
        }
    }

    private void handleAi(CommandSender sender, String[] args) {
        if (args.length == 0) {
            tell(sender, "Usage: /ai <question>");
            return;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("reload") && sender.hasPermission("voidai.admin")) {
            reloadConfig();
            loadSettings();
            tell(sender, "Config reloaded.");
            return;
        }
        if (!getConfig().getBoolean("allow-everyone") && !sender.hasPermission("voidai.use")) {
            tell(sender, "The AI helper is limited to staff right now.");
            return;
        }
        if (settings.apiKey().isEmpty()) {
            tell(sender, "The AI helper isn't set up yet.");
            return;
        }

        String question = String.join(" ", args);
        int maxChars = getConfig().getInt("limits.max-question-chars", 200);
        if (question.length() > maxChars) {
            tell(sender, "Keep your question under " + maxChars + " characters.");
            return;
        }

        String name = sender.getName();
        if (waiting.contains(name)) {
            tell(sender, "Still working on your last question.");
            return;
        }
        long now = System.currentTimeMillis();
        long secondsLeft = (cooldownUntil.getOrDefault(name, 0L) - now + 999) / 1000;
        if (secondsLeft > 0) {
            tell(sender, "Wait " + secondsLeft + "s before asking again.");
            return;
        }
        if (!takeDailyRequest()) {
            tell(sender, "The AI helper has hit today's limit. Try again tomorrow.");
            return;
        }

        cooldownUntil.put(name, now + getConfig().getLong("limits.cooldown-seconds", 30) * 1000);
        waiting.add(name);
        tell(sender, "Thinking...");

        gemini.ask(settings, question).whenComplete((answer, error) -> {
            // This runs on an HTTP thread: hop back to the main thread before using Bukkit.
            if (isEnabled()) {
                getServer().getScheduler().runTask(this, () -> deliver(sender, answer, error));
            }
        });
    }

    private void deliver(CommandSender sender, String answer, Throwable error) {
        waiting.remove(sender.getName());
        String reply;
        if (error == null) {
            reply = clean(answer, getConfig().getInt("limits.max-reply-chars", 500));
        } else {
            Throwable cause = error instanceof CompletionException && error.getCause() != null
                    ? error.getCause() : error;
            getLogger().warning("Gemini request failed: " + cause);
            reply = friendlyError(cause);
        }
        if (sender instanceof Player player && !player.isOnline()) {
            return;
        }
        for (String line : reply.split("\n")) {
            if (!line.isBlank()) {
                tell(sender, line);
            }
        }
    }

    private static String friendlyError(Throwable cause) {
        if (cause instanceof GeminiClient.ApiException api) {
            return switch (api.status) {
                case 200 -> "I couldn't answer that one. Try rephrasing.";
                case 429 -> "The AI is out of quota for now. Try again later.";
                default -> "The AI helper isn't working right now. Please tell staff.";
            };
        }
        return "Couldn't reach the AI. Try again in a bit.";
    }

    // Model output stays plain text: MiniMessage parsing would let it add click-to-run commands.
    private static String clean(String text, int maxChars) {
        String plain = text.replaceAll("(?m)^\\s*[*-]\\s+", "- ")
                .replaceAll("(?m)^#+\\s*", "")
                .replace("**", "")
                .replace("`", "")
                .replace("\u00A7", "")
                .replaceAll("[\\p{Cntrl}&&[^\\n]]", " ")
                .strip();
        return plain.length() <= maxChars ? plain : plain.substring(0, maxChars).strip() + "...";
    }

    private void tell(CommandSender sender, String text) {
        sender.sendMessage(PREFIX.append(Component.text(text, NamedTextColor.WHITE)));
    }

    private void loadSettings() {
        FileConfiguration config = getConfig();
        settings = new GeminiClient.Settings(
                config.getString("gemini.api-key", "").strip(),
                config.getString("gemini.model", "gemini-3.5-flash-lite").strip(),
                config.getString("system-prompt", ""),
                config.getInt("gemini.max-output-tokens", 1024),
                Duration.ofSeconds(config.getInt("gemini.timeout-seconds", 20)));
    }

    private boolean takeDailyRequest() {
        LocalDate today = LocalDate.now(QUOTA_ZONE);
        if (!today.equals(usageDay)) {
            usageDay = today;
            usedToday = 0;
        }
        if (usedToday >= getConfig().getInt("limits.daily-request-cap", 200)) {
            return false;
        }
        usedToday++;
        saveUsage();
        return true;
    }

    // The count is kept on disk so a restart (e.g. FalixNodes stopping when idle) can't reset the cap.
    private void loadUsage() {
        try {
            String[] saved = Files.readString(usageFile()).strip().split(" ");
            usageDay = LocalDate.parse(saved[0]);
            usedToday = Integer.parseInt(saved[1]);
        } catch (NoSuchFileException e) {
            // First run.
        } catch (IOException | RuntimeException e) {
            getLogger().warning("Couldn't read usage.txt: " + e);
        }
    }

    private void saveUsage() {
        try {
            Files.writeString(usageFile(), usageDay + " " + usedToday); // a few bytes, fine on the main thread
        } catch (IOException e) {
            getLogger().warning("Couldn't save usage.txt: " + e);
        }
    }

    private Path usageFile() {
        return getDataFolder().toPath().resolve("usage.txt");
    }
}
