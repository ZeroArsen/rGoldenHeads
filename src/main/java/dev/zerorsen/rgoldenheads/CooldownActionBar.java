package dev.zerorsen.rgoldenheads;

import com.google.gson.JsonParseException;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Counts an item's cooldown down on the eater's action bar ("10s", "9s", ... "1s").
 *
 * <p>The time left is read from the player's real cooldown every few ticks rather than
 * counted separately, so a shared cooldown group, a death or another plugin resetting the
 * cooldown all show correctly. One countdown per player: eating another item replaces it.
 * The task runs on the player's own scheduler, so it is Folia-safe and ends when they leave.
 */
public final class CooldownActionBar implements Listener {

    private static final long PERIOD_TICKS = 2L;
    // The cooldown is applied just after the consume event. Wait this long for it to appear
    // before deciding the item had none (another plugin may have cleared it straight away).
    private static final long START_GRACE_TICKS = 10L;

    private final Plugin plugin;
    private final ConsumableRegistry registry;
    private final Settings settings;
    private final Map<UUID, ScheduledTask> running = new ConcurrentHashMap<>();

    public CooldownActionBar(Plugin plugin, ConsumableRegistry registry, Settings settings) {
        this.plugin = plugin;
        this.registry = registry;
        this.settings = settings;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onConsume(PlayerItemConsumeEvent event) {
        if (!settings.cooldownActionBar()) {
            return;
        }
        String id = ItemBuilder.idOf(event.getItem());
        ConsumableSpec spec = id == null ? null : registry.byId(id);
        if (spec == null || spec.cooldownSeconds() == null) {
            return;
        }
        start(event.getPlayer(), event.getItem().clone(), spec);
    }

    private void start(Player player, ItemStack item, ConsumableSpec spec) {
        Countdown countdown = new Countdown(player, item, spec.displayName(), icon(spec));
        ScheduledTask task = player.getScheduler().runAtFixedRate(plugin, countdown::tick,
                () -> running.remove(player.getUniqueId(), countdown.task), 1L, PERIOD_TICKS);
        if (task == null) {
            return;  // the player is already gone
        }
        countdown.task = task;
        ScheduledTask previous = running.put(player.getUniqueId(), task);
        if (previous != null) {
            previous.cancel();
        }
    }

    private final class Countdown {
        private final Player player;
        private final ItemStack item;
        private final Component name;
        private final Component icon;
        private volatile ScheduledTask task;
        private long age;
        private boolean seen;
        private int shown = -1;

        Countdown(Player player, ItemStack item, Component name, Component icon) {
            this.player = player;
            this.item = item;
            this.name = name;
            this.icon = icon;
        }

        void tick(ScheduledTask self) {
            age += PERIOD_TICKS;
            int ticksLeft = player.getCooldown(item);
            if (ticksLeft <= 0 && !seen && age <= START_GRACE_TICKS) {
                return;
            }
            if (ticksLeft <= 0 || !settings.cooldownActionBar()) {
                if (seen) {
                    // Clear the last "1s" instead of letting it linger while it fades out
                    player.sendActionBar(Component.empty());
                }
                self.cancel();
                running.remove(player.getUniqueId(), self);
                return;
            }
            seen = true;
            int seconds = secondsLeft(ticksLeft);
            if (seconds != shown) {
                shown = seconds;
                Component line = render(settings.cooldownActionBarFormat(), icon, name, seconds);
                if (!Component.empty().equals(line)) {
                    player.sendActionBar(line);
                }
            }
        }
    }

    /** Whole seconds left, rounded up: a 10 second cooldown shows 10 first and 1 last. */
    public static int secondsLeft(int ticks) {
        return (ticks + 19) / 20;
    }

    /** The action bar line. Public for the smoke-test harness; not a supported API. */
    public static Component render(String format, Component icon, Component name, int seconds) {
        // Legacy text has no way to carry a picture; it would print "[unknown player head]"
        if (Text.isLegacy(format)) {
            icon = Component.empty();
        }
        if (Component.empty().equals(icon)) {
            // Without a picture, don't leave the space that followed it hanging in front
            format = format.replace("<icon> ", "").replace("<icon>", "");
        }
        return Text.parse(format, Map.of("icon", icon, "item", name, "seconds", Component.text(seconds)));
    }

    /**
     * The item drawn inline in text: its own head skin, or else its item texture. Text can
     * only carry pictures from Minecraft 1.21.9 on; older servers get an empty icon. Built
     * from JSON because the API this jar compiles against predates object components.
     * Public for the smoke-test harness; not a supported API.
     */
    public static Component icon(ConsumableSpec spec) {
        String json;
        if (spec.skinTexture() != null) {
            json = "{\"type\":\"object\",\"player\":{\"properties\":[{\"name\":\"textures\",\"value\":\""
                    + spec.skinTexture() + "\"}]},\"hat\":true}";
        } else if (!spec.material().isBlock()) {
            json = "{\"type\":\"object\",\"atlas\":\"minecraft:blocks\",\"sprite\":\"minecraft:item/"
                    + spec.material().getKey().getKey() + "\"}";
        } else {
            // A block item is drawn from a 3D model, not a sprite, so there is no picture to use
            return Component.empty();
        }
        try {
            return GsonComponentSerializer.gson().deserialize(json);
        } catch (JsonParseException unsupported) {
            return Component.empty();
        }
    }
}
