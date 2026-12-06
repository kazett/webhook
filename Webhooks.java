package id.kazet.webhooks;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

public class Webhooks extends JavaPlugin implements Listener {

    /** Satu webhook = satu antrian sendiri (rate limit Discord per webhook). */
    private static class Hook {
        final String url;
        final ConcurrentLinkedQueue<String> queue = new ConcurrentLinkedQueue<>();
        volatile long pausedUntil = 0;

        Hook(String url) {
            this.url = url;
        }
    }

    private final HttpClient http = HttpClient.newHttpClient();
    private volatile List<Hook> hooks = List.of();
    private volatile Hook chatHook, deathHook, joinLeaveHook;
    private volatile String serverName = "Server";

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();

        getServer().getPluginManager().registerEvents(this, this);
        getServer().getScheduler().runTaskTimerAsynchronously(this, this::flushAll, 20L, 20L);

        send(joinLeaveHook, null, "**Server online** :green_circle:");
    }

    @Override
    public void onDisable() {
        send(joinLeaveHook, null, "**Server offline** :red_circle:");
        // kirim sisa antrian secara sinkron sebelum server mati
        for (Hook h : hooks) {
            String body;
            while ((body = h.queue.poll()) != null) {
                try {
                    http.send(request(h, body), HttpResponse.BodyHandlers.discarding());
                } catch (Exception ignored) {
                }
            }
        }
    }

    // ===== Config / reload =====

    /** Baca ulang config.yml dan bangun ulang 3 webhook. Antrian dipertahankan kalau URL sama. */
    private void loadSettings() {
        reloadConfig();
        serverName = getConfig().getString("server-name", "Server");

        List<Hook> old = hooks;
        List<Hook> fresh = new ArrayList<>();
        Hook chat = makeHook("chatlog-webhook", "chatlog", old, fresh);
        Hook death = makeHook("deathlog-webhook", "deathlog", old, fresh);
        Hook joinLeave = makeHook("joinleave-webhook", "join/leave log", old, fresh);

        chatHook = chat;
        deathHook = death;
        joinLeaveHook = joinLeave;
        hooks = fresh;
    }

    private Hook makeHook(String key, String label, List<Hook> old, List<Hook> fresh) {
        String url = getConfig().getString(key, "");
        if (url == null || url.isBlank() || url.contains("GANTI")) {
            getLogger().warning("Webhook " + label + " belum diisi (" + key + "), fitur ini nonaktif.");
            return null;
        }
        url = url.trim();
        for (Hook h : fresh) {
            if (h.url.equals(url)) return h; // URL sama dipakai 2 fitur -> satu antrian
        }
        Hook found = null;
        for (Hook h : old) {
            if (h.url.equals(url)) {
                found = h;
                break;
            }
        }
        Hook hook = found != null ? found : new Hook(url);
        fresh.add(hook);
        return hook;
    }

    private String status(String label, Hook h) {
        return (h != null ? "§a✔ " : "§c✘ ") + "§7" + label;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!sender.hasPermission("webhooks.admin")) {
            sender.sendMessage("§cKamu tidak punya izin.");
            return true;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            loadSettings();
            sender.sendMessage("§a[Webhooks] Config di-reload.");
            sender.sendMessage(status("chatlog", chatHook));
            sender.sendMessage(status("deathlog", deathHook));
            sender.sendMessage(status("join/leave log", joinLeaveHook));
            return true;
        }
        sender.sendMessage("§eGunakan: /" + label + " reload");
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        if (args.length == 1 && sender.hasPermission("webhooks.admin")
                && "reload".startsWith(args[0].toLowerCase())) {
            return List.of("reload");
        }
        return List.of();
    }

    // ===== Events =====

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChat(AsyncChatEvent e) {
        String msg = PlainTextComponentSerializer.plainText().serialize(e.message());
        send(chatHook, e.getPlayer().getName(), msg);
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        if (e.deathMessage() == null) return;
        String m = PlainTextComponentSerializer.plainText().serialize(e.deathMessage());
        send(deathHook, null, ":skull: " + m);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        send(joinLeaveHook, null, ":inbox_tray: **" + e.getPlayer().getName() + "** join server");
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        send(joinLeaveHook, null, ":outbox_tray: **" + e.getPlayer().getName() + "** keluar server");
    }

    // ===== Kirim =====

    /** name == null -> pesan sistem (pakai nama server). */
    private void send(Hook hook, String name, String content) {
        if (hook == null) return;
        StringBuilder sb = new StringBuilder("{");
        sb.append("\"username\":\"").append(esc(name != null ? name : serverName)).append("\",");
        if (name != null) {
            sb.append("\"avatar_url\":\"https://mc-heads.net/avatar/").append(esc(name)).append("\",");
        }
        sb.append("\"content\":\"").append(esc(cut(content))).append("\",");
        sb.append("\"allowed_mentions\":{\"parse\":[]}}");
        hook.queue.add(sb.toString());
    }

    private void flushAll() {
        for (Hook h : hooks) flush(h);
    }

    private void flush(Hook h) {
        if (System.currentTimeMillis() < h.pausedUntil) return;
        int sent = 0;
        String body;
        while (sent < 5 && (body = h.queue.poll()) != null) {
            sent++;
            try {
                HttpResponse<String> res = http.send(request(h, body), HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() == 429) {
                    // kena rate limit: balikin pesan ke antrian & jeda 5 detik
                    h.queue.add(body);
                    h.pausedUntil = System.currentTimeMillis() + 5000;
                    return;
                }
            } catch (Exception ex) {
                getLogger().warning("Gagal kirim ke Discord: " + ex.getMessage());
            }
        }
    }

    private HttpRequest request(Hook h, String body) {
        return HttpRequest.newBuilder(URI.create(h.url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
    }

    private String cut(String s) {
        return s.length() > 1900 ? s.substring(0, 1900) : s;
    }

    private String esc(String s) {
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> { }
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.toString();
    }
}
