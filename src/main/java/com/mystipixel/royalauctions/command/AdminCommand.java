package com.mystipixel.royalauctions.command;

import com.mystipixel.royalauctions.gui.GuiManager;
import com.mystipixel.royalauctions.message.MessageManager;
import com.mystipixel.royalauctions.util.Text;
import com.mystipixel.royalauctions.service.AuctionService;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Stream;

/** {@code /ah admin ...}: looking into a player's listings, taking listings down, banning items and what profiles leave behind. */
final class AdminCommand {

    private static final List<String> SUBS = List.of("view", "remove", "remove-all", "ban", "unban", "bans", "unbind", "old-data", "skyblock-removed");

    private final GuiManager gui;
    private final MessageManager messages;
    private final ProfileAdmin profiles;

    AdminCommand(GuiManager gui, MessageManager messages, ProfileAdmin profiles) {
        this.profiles = profiles;
        this.gui = gui;
        this.messages = messages;
    }

    /** {@code args[0]} is "admin". */
    void run(CommandSender sender, String[] args) {
        if (!sender.hasPermission("royalauctions.admin")) {
            messages.send(sender, "general.no-permission");
            return;
        }
        AuctionService service = gui.service();
        switch (args.length < 2 ? "" : args[1].toLowerCase(Locale.ROOT)) {
            case "view" -> {
                UUID seller = args.length >= 3 ? seller(sender, args[2]) : usage(sender);
                Integer page = args.length > 3 ? page(args[3]) : Integer.valueOf(1);
                if (seller == null) return;
                if (page == null) usage(sender);
                else service.adminView(sender, seller, args[2], page);
            }
            case "remove" -> {
                boolean delete = args.length == 5 && args[3].equalsIgnoreCase("delete") && args[4].equalsIgnoreCase("confirm");
                boolean giveBack = args.length == 3 || args.length == 4 && args[3].equalsIgnoreCase("return");
                UUID id = args.length >= 3 ? uuid(args[2]) : null;
                if (id != null && (delete || giveBack)) service.adminRemove(sender, id, giveBack);
                else if (args.length == 4 && args[3].equalsIgnoreCase("delete")) messages.send(sender, "admin.delete-confirm");
                else usage(sender);
            }
            case "remove-all" -> {
                if (args.length != 4 || !args[3].equalsIgnoreCase("confirm")) {
                    messages.send(sender, "admin.remove-all-confirm");
                } else if (args[2].equals("*")) {
                    service.adminRemoveAll(sender, null);
                } else {
                    UUID seller = seller(sender, args[2]);
                    if (seller != null) service.adminRemoveAll(sender, seller);
                }
            }
            case "unbind" -> {
                boolean confirmed = args.length > 3 && args[args.length - 1].equalsIgnoreCase("confirm");
                int words = confirmed ? args.length - 1 : args.length;
                UUID player = args.length < 3 ? usage(sender) : seller(sender, args[2]);
                // a profile's name may have spaces
                String target = words > 3 ? String.join(" ", Arrays.copyOfRange(args, 3, words)) : null;
                if (player != null) profiles.unbind(sender, player, args[2], target, confirmed);
            }
            case "old-data" -> {
                UUID player = args.length == 3 ? seller(sender, args[2]) : null;
                if (args.length == 2) profiles.oldData(sender);
                else if (args.length > 3) usage(sender);
                else if (player != null) profiles.moveOldData(sender, player, args[2]);
            }
            case "skyblock-removed" -> profiles.skyblockRemoved(sender, args.length == 3 && args[2].equalsIgnoreCase("confirm"));
            case "ban" -> {
                String key = args.length == 3 ? args[2] : args.length == 2 ? held(sender) : null;
                if (key != null) service.adminBan(sender, key);
                else if (args.length > 3) usage(sender);
                else messages.send(sender, "admin.ban-hold-item");
            }
            case "unban" -> {
                if (args.length == 3) service.adminUnban(sender, args[2]);
                else usage(sender);
            }
            case "bans" -> {
                var banned = service.banned().all();
                messages.send(sender, banned.isEmpty() ? "admin.bans-none" : "admin.bans", "items", String.join(", ", banned));
            }
            default -> usage(sender);
        }
    }

    List<String> complete(CommandSender sender, String[] args) {
        if (!sender.hasPermission("royalauctions.admin") || args.length < 2) {
            return List.of();
        }
        String sub = args[1].toLowerCase(Locale.ROOT);
        Stream<String> options = switch (args.length) {
            case 2 -> SUBS.stream();
            case 3 -> switch (sub) {
                case "skyblock-removed" -> Stream.of("confirm");
                case "view", "remove-all", "unbind", "old-data" -> Stream.concat(sub.equals("remove-all") ? Stream.of("*") : Stream.empty(),
                        Bukkit.getOnlinePlayers().stream().map(Player::getName));
                case "unban" -> gui.service().banned().all().stream();
                default -> Stream.empty();
            };
            case 4 -> sub.equals("remove") ? Stream.of("return", "delete") : sub.equals("remove-all") ? Stream.of("confirm") : Stream.empty();
            case 5 -> sub.equals("remove") && args[3].equalsIgnoreCase("delete") ? Stream.of("confirm") : Stream.empty();
            default -> Stream.empty();
        };
        String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
        return options.filter(option -> option.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
    }

    private UUID usage(CommandSender sender) {
        for (String line : messages.lines("admin.usage")) {
            // a messages.yml from 2026.52.2 has the unbind line here, about what it did then; usage-profiles has it now
            if (!line.contains("/ah admin unbind")) sender.sendMessage(Text.chat(line));
        }
        messages.sendLines(sender, "admin.usage-profiles");
        return null;
    }

    private String held(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            return null;
        }
        ItemStack held = player.getInventory().getItemInMainHand();
        return held.isEmpty() ? null : gui.categories().keyOf(held);
    }

    // a UUID, or the name of someone this server knows; anyone else would need a blocking Mojang request
    private UUID seller(CommandSender sender, String name) {
        UUID id = uuid(name);
        if (id != null) {
            return id;
        }
        Player online = Bukkit.getPlayerExact(name);
        OfflinePlayer known = online != null ? online : Bukkit.getOfflinePlayerIfCached(name);
        if (known == null) {
            messages.send(sender, "general.unknown-player", "player", name);
            return null;
        }
        return known.getUniqueId();
    }

    private static UUID uuid(String text) {
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Integer page(String text) {
        try {
            int page = Integer.parseInt(text);
            return page >= 1 && page <= 1_000_000 ? page : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
