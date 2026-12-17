package com.volmit.gsw;

import art.arcane.volmlib.util.config.BukkitConfigEditor;
import art.arcane.volmlib.util.diagnostics.BukkitDebugDump;
import art.arcane.volmlib.util.localization.BukkitLanguageSwitcher;
import com.volmit.gsw.config.ConfigService;
import com.volmit.gsw.gameplay.SwitchService;
import com.volmit.gsw.gui.ModeSelector;
import com.volmit.gsw.gui.SoundPicker;
import com.volmit.gsw.gui.WorldPicker;
import com.volmit.gsw.localization.LanguageService;
import com.volmit.gsw.metrics.MetricsService;
import io.github.slimjar.app.builder.SpigotApplicationBuilder;
import org.bukkit.GameMode;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * The plugin class. Startup and shutdown live in {@link GamemodeSwitcherLifecycle}: the packed jar keeps every class
 * this one names outside its compressed runtime, so this class stays small.
 */
public final class GamemodeSwitcher extends JavaPlugin {
    private final GamemodeSwitcherLifecycle lifecycle;

    public GamemodeSwitcher() {
        SupportedRuntime.requireSupported(getServer().getBukkitVersion(), Runtime.version().feature());
        getLogger().info("Loading libraries...");
        new SpigotApplicationBuilder(this).build();
        getLogger().info("Libraries loaded.");
        lifecycle = new GamemodeSwitcherLifecycle(this);
    }

    @Override
    public void onEnable() {
        lifecycle.enable();
    }

    @Override
    public void onDisable() {
        lifecycle.disable();
    }

    public String modeName(CommandSender sender, GameMode mode) {
        return lifecycle.modeName(sender, mode);
    }

    public String schedulerName() {
        return lifecycle.schedulerName();
    }

    public ConfigService getConfigService() {
        return lifecycle.getConfigService();
    }

    public LanguageService getLanguageService() {
        return lifecycle.getLanguageService();
    }

    public SwitchService getSwitchService() {
        return lifecycle.getSwitchService();
    }

    public BukkitLanguageSwitcher getLanguageSwitcher() {
        return lifecycle.getLanguageSwitcher();
    }

    public BukkitConfigEditor getConfigEditor() {
        return lifecycle.getConfigEditor();
    }

    public SoundPicker getSoundPicker() {
        return lifecycle.getSoundPicker();
    }

    public WorldPicker getWorldPicker() {
        return lifecycle.getWorldPicker();
    }

    public ModeSelector getSelector() {
        return lifecycle.getSelector();
    }

    public BukkitDebugDump getDebugDump() {
        return lifecycle.getDebugDump();
    }

    public MetricsService getMetricsService() {
        return lifecycle.getMetricsService();
    }
}
