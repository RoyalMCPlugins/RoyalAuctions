package com.mystipixel.royalauctions.command;

import com.mystipixel.royalauctions.data.AuctionTransactions;
import com.mystipixel.royalauctions.message.MessageManager;
import com.mystipixel.royalauctions.service.Workers;
import com.mystipixel.royalcommon.profile.ProfileScope;
import com.mystipixel.royalcommon.profile.ProfileScope.Outcome;
import com.mystipixel.royalcommon.profile.Skyblock;
import com.mystipixel.royalcommon.profile.SkyblockProfile;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The {@code /ah admin} commands about RoyalSkyblock profiles: things from before there were any, things left on a
 * profile that is gone, and a RoyalSkyblock that was removed for good.
 */
public final class ProfileAdmin {

    private static final int LISTED = 20;

    private final ProfileScope scope;
    private final AuctionTransactions transactions;
    private final Workers workers;
    private final MessageManager messages;
    private final Logger logger;

    public ProfileAdmin(ProfileScope scope, AuctionTransactions transactions, Workers workers, MessageManager messages, Logger logger) {
        this.scope = scope;
        this.transactions = transactions;
        this.workers = workers;
        this.messages = messages;
        this.logger = logger;
    }

    void oldData(CommandSender sender) {
        scope.oldData(LISTED + 1).whenComplete((players, error) -> workers.sync(() -> {
            if (error != null) {
                failed(sender, "listing auction data without a profile", error);
            } else if (players.isEmpty()) {
                messages.send(sender, "admin.old-data-none");
            } else {
                List<String> names = players.stream().limit(LISTED).map(ProfileAdmin::name).toList();
                messages.send(sender, "admin.old-data", "players", String.join(", ", names) + (players.size() > LISTED ? ", ..." : ""));
            }
        }));
    }

    void moveOldData(CommandSender sender, UUID player, String name) {
        scope.moveOldData(player).thenAccept(outcome -> tell(sender, name, outcome));
    }

    private void tell(CommandSender sender, String name, Outcome outcome) {
        logger.info(sender.getName() + " asked to move auction data of " + name + " to a profile or back: " + outcome);
        messages.send(sender, "admin.moving." + outcome.name().toLowerCase(Locale.ROOT).replace('_', '-'), "player", name);
    }

    /** Hands out what is left on profiles that aren't the player's any more. {@code target}: a name or id, or null. */
    void unbind(CommandSender sender, UUID player, String name, String target, boolean confirmed) {
        if (!scope.isPerPlayer() && scope.skyblock().state() == Skyblock.State.ABSENT) {
            messages.send(sender, "admin.unbind-not-confirmed");
            return;
        }
        if (scope.isPerPlayer()) {
            if (target != null || !confirmed) {
                messages.send(sender, "admin.unbind-confirm-removed", "player", name);
            } else {
                handBack(sender, player, name);
            }
            return;
        }
        if (target == null) {
            messages.send(sender, "admin.unbind-usage");
            return;
        }
        scope.skyblock().profilesOf(player).whenComplete((profiles, error) -> workers.sync(() -> {
            if (error != null) {
                failed(sender, "reading the profiles of " + name, error);
                return;
            }
            SkyblockProfile to = profiles.stream().filter(profile -> target.equalsIgnoreCase(profile.name())
                    || target.equalsIgnoreCase(profile.id().toString())).findFirst().orElse(null);
            if (to == null) {
                messages.send(sender, "admin.unbind-no-profile", "player", name, "profile", target,
                        "profiles", String.join(", ", profiles.stream().map(SkyblockProfile::name).toList()));
            } else if (to.ironman()) {
                messages.send(sender, "admin.unbind-ironman", "profile", to.name());
            } else if (!confirmed) {
                messages.send(sender, "admin.unbind-confirm", "player", name, "profile", to.name());
            } else {
                Set<UUID> own = new HashSet<>();
                profiles.forEach(profile -> own.add(profile.id()));
                release(sender, player, name, own, to);
            }
        }));
    }

    private void release(CommandSender sender, UUID player, String name, Set<UUID> own, SkyblockProfile to) {
        String by = sender.getName();
        workers.async(() -> {
            try {
                List<UUID> left = new ArrayList<>(transactions.profilesOf(player));
                left.removeAll(own);
                for (UUID gone : left) {
                    transactions.moveProfile(player, gone, to.id());
                    logger.info(by + " moved the auctions, items and money of " + name + " (" + player + ") on profile " + gone
                            + ", which is not theirs any more, to " + to.name() + " (" + to.id() + ").");
                }
                workers.sync(() -> messages.send(sender, left.isEmpty() ? "admin.unbind-nothing" : "admin.unbound",
                        "player", name, "profile", to.name()));
            } catch (Exception e) {
                workers.sync(() -> failed(sender, "moving auctions of " + name, e));
            }
        });
    }

    private void handBack(CommandSender sender, UUID player, String name) {
        workers.async(() -> {
            try {
                List<UUID> profiles = List.copyOf(transactions.profilesOf(player));
                workers.sync(() -> handBack(sender, player, name, profiles, 0));
            } catch (Exception e) {
                workers.sync(() -> failed(sender, "reading the profiles of " + name, e));
            }
        });
    }

    private void handBack(CommandSender sender, UUID player, String name, List<UUID> profiles, int next) {
        if (next >= profiles.size()) {
            tell(sender, name, profiles.isEmpty() ? Outcome.NOTHING_THERE : Outcome.MOVED);
            return;
        }
        scope.handBack(player, profiles.get(next)).thenAccept(outcome -> {
            if (outcome == Outcome.MOVED || outcome == Outcome.NOTHING_THERE) {
                handBack(sender, player, name, profiles, next + 1);
            } else if (outcome == Outcome.NOT_NOW) {
                messages.send(sender, "admin.unbind-not-confirmed");
            } else {
                tell(sender, name, outcome);
            }
        });
    }

    void skyblockRemoved(CommandSender sender, boolean confirmed) {
        if (!confirmed) {
            messages.send(sender, "admin.skyblock-removed-explain");
            return;
        }
        try {
            messages.send(sender, scope.confirmRemoval(sender.getName()) ? "admin.skyblock-removed-confirmed"
                    : "admin.skyblock-removed-still-here");
        } catch (IOException e) {
            failed(sender, "noting that RoyalSkyblock was removed", e);
        }
    }

    private void failed(CommandSender sender, String what, Throwable error) {
        logger.log(Level.SEVERE, "Error " + what, error);
        messages.send(sender, "admin.failed", "reason", String.valueOf(error.getMessage()));
    }

    private static String name(UUID player) {
        String name = Bukkit.getOfflinePlayer(player).getName();
        return name == null ? player.toString() : name;
    }
}
