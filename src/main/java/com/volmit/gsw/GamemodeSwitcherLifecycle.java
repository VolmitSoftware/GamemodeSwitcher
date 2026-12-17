package com.volmit.gsw;

import art.arcane.volmlib.util.config.BukkitConfigEditor;
import art.arcane.volmlib.util.config.ConfigEditorDocument;
import art.arcane.volmlib.util.diagnostics.BukkitDebugDump;
import art.arcane.volmlib.util.localization.BukkitLanguageSwitcher;
import art.arcane.volmlib.util.localization.LocalizationSnapshot;
import art.arcane.volmlib.util.localization.MessageArgs;
import art.arcane.volmlib.util.plugin.ComponentText;
import art.arcane.volmlib.util.scheduling.FoliaScheduler;
import com.volmit.gsw.command.CommandService;
import com.volmit.gsw.config.ConfigReloader;
import com.volmit.gsw.config.ConfigService;
import com.volmit.gsw.config.RuntimeConfig;
import com.volmit.gsw.debug.SwitcherDebugContributor;
import com.volmit.gsw.gameplay.SwitchService;
import com.volmit.gsw.gui.ConfigMenu;
import com.volmit.gsw.gui.ModeSelector;
import com.volmit.gsw.gui.SoundPicker;
import com.volmit.gsw.gui.WorldPicker;
import com.volmit.gsw.localization.LanguageService;
import com.volmit.gsw.localization.SwitcherMessages;
import com.volmit.gsw.metrics.MetricsService;
import com.volmit.gsw.presentation.ChatMenuStyle;
import com.volmit.gsw.presentation.SplashScreen;
import com.volmit.gsw.presentation.SwitchFeedback;
import art.arcane.volmlib.util.update.BukkitUpdateService;
import org.bukkit.GameMode;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

final class GamemodeSwitcherLifecycle {
    private final GamemodeSwitcher plugin;
    private final Object configurationLock = new Object();
    private final Set<String> pendingLanguageInstalls = ConcurrentHashMap.newKeySet();

    private ConfigService configService;
    private LanguageService languageService;
    private SwitchService switchService;
    private BukkitLanguageSwitcher languageSwitcher;
    private BukkitConfigEditor configEditor;
    private BukkitDebugDump debugDump;
    private ModeSelector selector;
    private SoundPicker soundPicker;
    private WorldPicker worldPicker;
    private ConfigReloader reloader;
    private MetricsService metricsService;
    private ExecutorService reloadWorker;
    private BukkitUpdateService updates;
    private volatile boolean closing;

    GamemodeSwitcherLifecycle(GamemodeSwitcher plugin) {
        this.plugin = plugin;
    }

    void enable() {
        closing = false;
        try {
            configService = new ConfigService(plugin.getDataFolder());
            configService.initialize();
            languageService = new LanguageService(plugin.getDataFolder(), plugin.getLogger());
            languageService.sourceFailure().ifPresent(failure -> plugin.getLogger().log(Level.WARNING,
                    "Language source is unavailable; built-in English and installed language files remain active",
                    failure));
            languageService.initialize(configService.runtime().language());
            languageService.initializeSelections(() -> configService.runtime().language(), this::selectDefaultLanguage);
            reloadWorker = Executors.newSingleThreadExecutor(task -> {
                Thread thread = new Thread(task, "GamemodeSwitcher-Reload");
                thread.setDaemon(true);
                return thread;
            });
            selector = new ModeSelector(plugin);
            SwitchFeedback feedback = new SwitchFeedback(new SwitchFeedback.Dependencies(
                    plugin, configService, languageService));
            switchService = new SwitchService(new SwitchService.Dependencies(plugin, configService, languageService, feedback));
            plugin.getServer().getPluginManager().registerEvents(switchService, plugin);
            languageSwitcher = BukkitLanguageSwitcher.register(plugin, languageService.selections(),
                    new BukkitLanguageSwitcher.Options("gsw", "gamemodeswitcher.config", ChatMenuStyle.theme(),
                            languageService.directorResolver(), languageService.editorOptions(),
                            (sender, change) -> ComponentText.markup(languageService.render(sender,
                                    SwitcherMessages.CONFIG_SAVED, MessageArgs.builder()
                                            .untrusted("setting", change.key())
                                            .untrusted("old", compact(change.before()))
                                            .untrusted("new", compact(change.after())).build())),
                            languageService.updateAction(), languageService.displayNames()));
            updates = BukkitUpdateService.register(plugin, new BukkitUpdateService.Options(
                    "VolmitSoftware", "GamemodeSwitcher", "gamemodeswitcher.update",
                    () -> configService.runtime().updateNotifications()));
            configEditor = BukkitConfigEditor.register(plugin, new BukkitConfigEditor.Options(
                    this::loadConfigurationDocument, this::saveConfiguration,
                    new BukkitConfigEditor.Presentation("gamemodeswitcher.config", ChatMenuStyle.theme(),
                            languageService.directorResolver())));
            configEditor.configureFeedback(new BukkitConfigEditor.Feedback(false,
                    (player, change) -> ComponentText.markup(languageService.render(player,
                            SwitcherMessages.CONFIG_SAVED, MessageArgs.builder()
                                    .untrusted("setting", change.setting())
                                    .untrusted("old", change.before())
                                    .untrusted("new", change.after()).build())),
                    (player, key, arguments) -> ComponentText.markup(languageService.render(player, SwitcherMessages.PREFIX)
                            + languageService.renderWithoutPrefix(player, key, arguments))));
            soundPicker = new SoundPicker(plugin);
            worldPicker = new WorldPicker(plugin);
            ConfigMenu.configure(plugin);
            debugDump = BukkitDebugDump.create(plugin, new BukkitDebugDump.Options(
                    () -> configService.runtime().debugUpload(), new SwitcherDebugContributor(plugin),
                    new BukkitDebugDump.Presentation("/gsw debug dump", "/gsw debug", ChatMenuStyle.theme(),
                            (key, arguments) -> ComponentText.literal(languageService.directorResolver().resolve(key, arguments)))));
            new CommandService(plugin).register();
            metricsService = new MetricsService(plugin);
            metricsService.reload(configService.runtime().metricsEnabled());
            reloader = new ConfigReloader(new ConfigReloader.Dependencies(plugin, configService,
                    this::hotReload, metricsService.configFile()));
            languageService.setSelfWriteListener(reloader::noteSelfWrite);
            reloader.start();
            languageService.startUpstreamCheck();
            requestConfiguredLanguage();
            SplashScreen.print(plugin);
            plugin.getLogger().info("GamemodeSwitcher enabled with " + schedulerName() + " scheduling.");
        } catch (Exception | LinkageError failure) {
            plugin.getLogger().log(Level.SEVERE, "GamemodeSwitcher could not initialize", failure);
            plugin.getServer().getPluginManager().disablePlugin(plugin);
        }
    }

    void disable() {
        closing = true;
        if (languageService != null) {
            languageService.setSelfWriteListener(null);
        }
        closeService("configuration watcher", reloader);
        closeService("update notifier", updates);
        stopReloadWorker();
        closeService("bStats metrics", metricsService);
        closeService("game mode selector", selector);
        closeService("sound picker", soundPicker);
        closeService("world picker", worldPicker);
        closeService("configuration editor", configEditor);
        closeService("language editor", languageSwitcher);
        closeService("diagnostics", debugDump);
        closeService("gesture preferences", switchService);
        if (languageService != null) {
            try {
                languageService.close();
            } catch (RuntimeException | LinkageError failure) {
                plugin.getLogger().log(Level.SEVERE, "Could not close GamemodeSwitcher languages", failure);
            }
        }
    }

    String modeName(CommandSender sender, GameMode mode) {
        return ComponentText.markup(languageService.renderWithoutPrefix(sender, SwitcherMessages.mode(mode),
                MessageArgs.empty())).plain();
    }

    String schedulerName() {
        return FoliaScheduler.isFolia(plugin) ? "Folia region/entity" : "Bukkit main thread";
    }

    ConfigService getConfigService() {
        return configService;
    }

    LanguageService getLanguageService() {
        return languageService;
    }

    SwitchService getSwitchService() {
        return switchService;
    }

    BukkitLanguageSwitcher getLanguageSwitcher() {
        return languageSwitcher;
    }

    BukkitConfigEditor getConfigEditor() {
        return configEditor;
    }

    SoundPicker getSoundPicker() {
        return soundPicker;
    }

    WorldPicker getWorldPicker() {
        return worldPicker;
    }

    ModeSelector getSelector() {
        return selector;
    }

    BukkitDebugDump getDebugDump() {
        return debugDump;
    }

    MetricsService getMetricsService() {
        return metricsService;
    }

    private boolean reloadConfiguration() {
        try {
            boolean applied = languageService.selections().commitUpdate(this::reloadConfigurationLocked);
            if (applied) {
                requestConfiguredLanguage();
            }
            return applied;
        } catch (IOException | RuntimeException failure) {
            plugin.getLogger().log(Level.SEVERE, "Could not reload GamemodeSwitcher; previous settings remain active", failure);
            return false;
        }
    }

    private boolean reloadConfigurationLocked() throws IOException {
        synchronized (configurationLock) {
            if (closing) {
                return false;
            }
            metricsService.reload(configService.runtime().metricsEnabled());
            ConfigService.PreparedConfig configuration = configService.prepare();
            LanguageService.PreparedLanguage language = languageService.prepare(configuration.runtime().language());
            if (closing) {
                return false;
            }
            configService.install(configuration);
            languageService.install(language);
            languageService.reloadInstalledLocales();
            metricsService.reload(configuration.runtime().metricsEnabled());
            updates.reconfigure();
            switchService.clear();
            return true;
        }
    }

    private ConfigEditorDocument loadConfigurationDocument() throws IOException {
        synchronized (configurationLock) {
            requireActive();
            return configService.editorDocument(configService.prepare().source());
        }
    }

    private ConfigEditorDocument saveConfiguration(ConfigEditorDocument.Edit edit) throws IOException {
        ConfigEditorDocument saved = languageService.selections().commitUpdate(() -> saveConfigurationLocked(edit));
        requestConfiguredLanguage();
        return saved;
    }

    private ConfigEditorDocument saveConfigurationLocked(ConfigEditorDocument.Edit edit) throws IOException {
        synchronized (configurationLock) {
            requireActive();
            ConfigService.PreparedConfig prepared = configService.prepare(edit);
            RuntimeConfig configuration = prepared.runtime();
            LanguageService.PreparedLanguage language = languageService.prepare(configuration.language());
            requireActive();
            configService.save(edit.original().source(), prepared.source());
            languageService.install(language);
            metricsService.reload(configuration.metricsEnabled());
            updates.reconfigure();
            switchService.clear();
            return configService.editorDocument(configService.source());
        }
    }

    private void selectDefaultLanguage(String locale, LocalizationSnapshot snapshot) throws IOException {
        synchronized (configurationLock) {
            requireActive();
            configService.selectLanguage(locale);
            languageService.install(new LanguageService.PreparedLanguage(locale, languageService.languageFile(locale), snapshot, true));
        }
    }

    private void hotReload() {
        reloadAndNotify(true);
    }

    private void reloadAndNotify(boolean announceSuccess) {
        boolean success = reloadConfiguration();
        if (closing) {
            return;
        }
        if (success) {
            plugin.getLogger().info("Applied GamemodeSwitcher configuration and language file changes.");
            if (!announceSuccess) {
                return;
            }
        }
        FoliaScheduler.runGlobal(plugin, () -> {
            for (Player player : plugin.getServer().getOnlinePlayers()) {
                FoliaScheduler.runEntity(plugin, player, () -> {
                    if (player.hasPermission("gamemodeswitcher.config")) {
                        languageService.sendPrefixed(player, success
                                ? SwitcherMessages.HOT_RELOAD_SUCCESS : SwitcherMessages.HOT_RELOAD_FAILED);
                    }
                });
            }
        });
    }

    private void requestConfiguredLanguage() {
        if (closing) {
            return;
        }
        String locale = configService.runtime().language();
        if (languageService.languageFile(locale).isFile() || !languageService.isRepositoryLocale(locale)) {
            return;
        }
        if (!pendingLanguageInstalls.add(locale)) {
            return;
        }
        languageService.requestInstall(locale).whenComplete((content, failure) -> {
            pendingLanguageInstalls.remove(locale);
            if (failure != null) {
                plugin.getLogger().log(Level.WARNING, "Could not install GamemodeSwitcher language " + locale
                        + " from " + languageService.sourceDescription() + "; English remains available", failure);
                return;
            }
            scheduleLanguageReload(locale);
        });
    }

    private void scheduleLanguageReload(String locale) {
        if (closing || reloadWorker == null || !locale.equalsIgnoreCase(configService.runtime().language())) {
            return;
        }
        try {
            reloadWorker.execute(() -> reloadAndNotify(false));
        } catch (RejectedExecutionException failure) {
            if (!closing) {
                plugin.getLogger().log(Level.WARNING, "Could not apply installed GamemodeSwitcher language " + locale, failure);
            }
        }
    }

    private void requireActive() throws IOException {
        if (closing || Thread.currentThread().isInterrupted()) {
            throw new IOException("GamemodeSwitcher is stopping");
        }
    }

    private void stopReloadWorker() {
        if (reloadWorker == null) {
            return;
        }
        reloadWorker.shutdownNow();
        try {
            if (!reloadWorker.awaitTermination(5, TimeUnit.SECONDS)) {
                plugin.getLogger().warning("GamemodeSwitcher configuration work did not stop within five seconds.");
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            plugin.getLogger().log(Level.WARNING, "Interrupted while stopping GamemodeSwitcher configuration work", failure);
        }
    }

    private void closeService(String name, AutoCloseable service) {
        if (service == null) {
            return;
        }
        try {
            service.close();
        } catch (Exception | LinkageError failure) {
            plugin.getLogger().log(Level.SEVERE, "Could not close GamemodeSwitcher " + name, failure);
        }
    }

    private static String compact(String value) {
        String singleLine = value.replace('\n', ' ').replace('\r', ' ');
        return singleLine.length() > 100 ? singleLine.substring(0, 97) + "..." : singleLine;
    }
}
