package dev.streamsync.hook;

import dev.streamsync.StreamSyncPlugin;
import dev.streamsync.config.PluginConfig.LuckPermsSettings;
import net.luckperms.api.LuckPerms;
import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.model.data.DataMutateResult;
import net.luckperms.api.model.group.GroupManager;
import net.luckperms.api.model.user.User;
import net.luckperms.api.node.NodeType;
import net.luckperms.api.node.types.InheritanceNode;
import net.luckperms.api.node.types.PrefixNode;
import net.luckperms.api.node.types.SuffixNode;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * LuckPerms integration. Only adds/removes ONE node (an inheritance node for the live group, or one prefix/suffix
 * node), so existing ranks, primary groups and prefixes are never overwritten.
 * Uses {@code UserManager#loadUser} + conditional {@code UserManager#saveUser} so offline users work and redundant
 * storage writes are avoided. Operations for the same user are serialized so they can never race each other.
 *
 * <p>This class is only loaded when LuckPerms is installed (soft dependency).</p>
 */
public final class LuckPermsTagHook implements LiveTagHook {

    private final LuckPerms api;
    private final LuckPermsSettings settings;
    private final Logger logger;
    private final CompletableFuture<Void> ready;
    private final ConcurrentHashMap<UUID, CompletableFuture<Void>> queues = new ConcurrentHashMap<>();

    public LuckPermsTagHook(LuckPerms api, LuckPermsSettings settings, Logger logger) {
        this.api = Objects.requireNonNull(api, "api");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.logger = logger != null ? logger : Logger.getLogger(LuckPermsTagHook.class.getName());
        this.ready = settings.mode() == LuckPermsSettings.Mode.GROUP
                ? prepareGroup()
                : CompletableFuture.completedFuture(null);
    }

    public static LiveTagHook create(StreamSyncPlugin plugin, LuckPermsSettings settings) {
        LuckPermsTagHook hook = new LuckPermsTagHook(LuckPermsProvider.get(), settings, plugin.getLogger());
        plugin.getLogger().info("Hooked into LuckPerms (mode: " + settings.mode().name().toLowerCase().replace('_', '-')
                + (settings.mode() == LuckPermsSettings.Mode.GROUP ? ", group: " + settings.group() : "") + ").");
        return hook;
    }

    private CompletableFuture<Void> prepareGroup() {
        GroupManager groups = api.getGroupManager();
        return groups.loadGroup(settings.group()).thenCompose(existing -> {
            if (existing.isPresent()) {
                return CompletableFuture.<Void>completedFuture(null);
            }
            if (!settings.createGroupIfMissing()) {
                logger.warning("LuckPerms group '" + settings.group() + "' does not exist. Create it with: "
                        + "/lp creategroup " + settings.group());
                return CompletableFuture.<Void>completedFuture(null);
            }
            return groups.createAndLoadGroup(settings.group()).thenCompose(group -> {
                if (!settings.groupPrefix().isBlank() && group.getNodes(NodeType.PREFIX).isEmpty()) {
                    group.data().add(api.getNodeBuilderRegistry().forPrefix()
                            .prefix(settings.groupPrefix())
                            .priority(settings.groupPrefixPriority())
                            .build());
                }
                if (!settings.groupSuffix().isBlank() && group.getNodes(NodeType.SUFFIX).isEmpty()) {
                    group.data().add(api.getNodeBuilderRegistry().forSuffix()
                            .suffix(settings.groupSuffix())
                            .priority(settings.groupSuffixPriority())
                            .build());
                }
                return groups.saveGroup(group).thenRun(() ->
                        logger.info("Created LuckPerms group '" + settings.group() + "'."));
            });
        }).exceptionally(ex -> {
            logger.log(Level.WARNING, "Could not prepare LuckPerms group '" + settings.group() + "'", ex);
            return null;
        });
    }

    @Override
    public CompletableFuture<Void> apply(UUID uuid, boolean live) {
        if (uuid == null) {
            return CompletableFuture.completedFuture(null);
        }
        CompletableFuture<Void> next = queues.compute(uuid, (id, previous) -> {
            CompletableFuture<Void> base = previous == null ? ready : previous;
            return base
                    .handle((v, ex) -> (Void) null)
                    .thenCompose(v -> modify(id, live))
                    .exceptionally(ex -> {
                        logger.log(Level.WARNING, "LuckPerms update failed for " + id, ex);
                        return null;
                    });
        });
        next.whenComplete((v, ex) -> queues.remove(uuid, next));
        return next;
    }

    private CompletableFuture<Void> modify(UUID uuid, boolean live) {
        return api.getUserManager().loadUser(uuid).thenCompose(user -> {
            if (user == null || !applyToUser(user, live)) {
                return CompletableFuture.completedFuture(null);
            }
            return api.getUserManager().saveUser(user);
        });
    }

    boolean applyToUser(User user, boolean live) {
        return switch (settings.mode()) {
            case GROUP -> applyGroup(user, live);
            case META_PREFIX -> applyPrefix(user, live);
            case META_SUFFIX -> applySuffix(user, live);
        };
    }

    private boolean applyGroup(User user, boolean live) {
        String group = settings.group();
        boolean has = user.getNodes(NodeType.INHERITANCE).stream()
                .anyMatch(n -> n.getGroupName().equalsIgnoreCase(group) && n.getContexts().isEmpty() && !n.hasExpiry());
        if (live) {
            if (has) {
                return false;
            }
            InheritanceNode node = api.getNodeBuilderRegistry().forInheritance().group(group).build();
            DataMutateResult result = user.data().add(node);
            return result == null || result.wasSuccessful();
        }
        if (!has) {
            return false;
        }
        user.data().clear(NodeType.INHERITANCE.predicate(
                n -> n.getGroupName().equalsIgnoreCase(group) && n.getContexts().isEmpty() && !n.hasExpiry()));
        return true;
    }

    private boolean applyPrefix(User user, boolean live) {
        String prefix = settings.prefix();
        int priority = settings.prefixPriority();
        boolean has = user.getNodes(NodeType.PREFIX).stream()
                .anyMatch(n -> n.getPriority() == priority && n.getMetaValue().equals(prefix) && n.getContexts().isEmpty());
        if (live) {
            if (has) {
                return false;
            }
            PrefixNode node = api.getNodeBuilderRegistry().forPrefix()
                    .prefix(prefix)
                    .priority(priority)
                    .build();
            DataMutateResult result = user.data().add(node);
            return result == null || result.wasSuccessful();
        }
        if (!has) {
            return false;
        }
        user.data().clear(NodeType.PREFIX.predicate(
                n -> n.getPriority() == priority && n.getMetaValue().equals(prefix) && n.getContexts().isEmpty()));
        return true;
    }

    private boolean applySuffix(User user, boolean live) {
        String suffix = settings.suffix();
        int priority = settings.suffixPriority();
        boolean has = user.getNodes(NodeType.SUFFIX).stream()
                .anyMatch(n -> n.getPriority() == priority && n.getMetaValue().equals(suffix) && n.getContexts().isEmpty());
        if (live) {
            if (has) {
                return false;
            }
            SuffixNode node = api.getNodeBuilderRegistry().forSuffix()
                    .suffix(suffix)
                    .priority(priority)
                    .build();
            DataMutateResult result = user.data().add(node);
            return result == null || result.wasSuccessful();
        }
        if (!has) {
            return false;
        }
        user.data().clear(NodeType.SUFFIX.predicate(
                n -> n.getPriority() == priority && n.getMetaValue().equals(suffix) && n.getContexts().isEmpty()));
        return true;
    }

    @Override
    public String describe() {
        return "LuckPerms/" + settings.mode().name().toLowerCase().replace('_', '-');
    }
}
