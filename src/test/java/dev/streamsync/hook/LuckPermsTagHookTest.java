package dev.streamsync.hook;

import dev.streamsync.config.PluginConfig.LuckPermsSettings;
import net.luckperms.api.LuckPerms;
import net.luckperms.api.context.ImmutableContextSet;
import net.luckperms.api.model.data.DataMutateResult;
import net.luckperms.api.model.data.NodeMap;
import net.luckperms.api.model.group.Group;
import net.luckperms.api.model.group.GroupManager;
import net.luckperms.api.model.user.User;
import net.luckperms.api.model.user.UserManager;
import net.luckperms.api.node.Node;
import net.luckperms.api.node.NodeBuilderRegistry;
import net.luckperms.api.node.NodeType;
import net.luckperms.api.node.types.InheritanceNode;
import net.luckperms.api.node.types.PrefixNode;
import net.luckperms.api.node.types.SuffixNode;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LuckPermsTagHookTest {

    private static final ImmutableContextSet EMPTY_CONTEXT = contextSet(true);
    private static final ImmutableContextSet SERVER_CONTEXT = contextSet(false);

    private static ImmutableContextSet contextSet(boolean empty) {
        return (ImmutableContextSet) Proxy.newProxyInstance(
                ImmutableContextSet.class.getClassLoader(),
                new Class<?>[]{ImmutableContextSet.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isEmpty" -> empty;
                    default -> null;
                });
    }

    private static InheritanceNode inheritanceNode(String group, ImmutableContextSet contexts, boolean hasExpiry) {
        return (InheritanceNode) Proxy.newProxyInstance(
                InheritanceNode.class.getClassLoader(),
                new Class<?>[]{InheritanceNode.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getType" -> NodeType.INHERITANCE;
                    case "getGroupName" -> group;
                    case "getContexts" -> contexts;
                    case "hasExpiry" -> hasExpiry;
                    case "equals" -> args != null && args.length == 1 && proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> null;
                });
    }

    private static PrefixNode prefixNode(String prefix, int priority, ImmutableContextSet contexts) {
        return (PrefixNode) Proxy.newProxyInstance(
                PrefixNode.class.getClassLoader(),
                new Class<?>[]{PrefixNode.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getType" -> NodeType.PREFIX;
                    case "getMetaValue" -> prefix;
                    case "getPriority" -> priority;
                    case "getContexts" -> contexts;
                    case "hasExpiry" -> false;
                    case "equals" -> args != null && args.length == 1 && proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> null;
                });
    }

    private static SuffixNode suffixNode(String suffix, int priority, ImmutableContextSet contexts) {
        return (SuffixNode) Proxy.newProxyInstance(
                SuffixNode.class.getClassLoader(),
                new Class<?>[]{SuffixNode.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getType" -> NodeType.SUFFIX;
                    case "getMetaValue" -> suffix;
                    case "getPriority" -> priority;
                    case "getContexts" -> contexts;
                    case "hasExpiry" -> false;
                    case "equals" -> args != null && args.length == 1 && proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> null;
                });
    }

    private static final class FakeLuckPerms {
        final Map<UUID, List<Node>> userNodes = new ConcurrentHashMap<>();
        final AtomicInteger saveCount = new AtomicInteger();
        final AtomicInteger loadCount = new AtomicInteger();
        volatile Function<UUID, CompletableFuture<User>> customLoader;

        User userProxy(UUID uuid) {
            List<Node> nodes = userNodes.computeIfAbsent(uuid, k -> new ArrayList<>());
            NodeMap nodeMap = (NodeMap) Proxy.newProxyInstance(
                    NodeMap.class.getClassLoader(),
                    new Class<?>[]{NodeMap.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "add" -> {
                            nodes.add((Node) args[0]);
                            yield DataMutateResult.SUCCESS;
                        }
                        case "clear" -> {
                            if (args != null && args.length == 1 && args[0] instanceof Predicate<?> pred) {
                                @SuppressWarnings("unchecked")
                                Predicate<Node> p = (Predicate<Node>) pred;
                                nodes.removeIf(p);
                            }
                            yield null;
                        }
                        case "toCollection" -> List.copyOf(nodes);
                        default -> null;
                    });
            return (User) Proxy.newProxyInstance(
                    User.class.getClassLoader(),
                    new Class<?>[]{User.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getUniqueId" -> uuid;
                        case "data" -> nodeMap;
                        case "getNodes" -> {
                            if (args != null && args.length == 1 && args[0] instanceof NodeType<?> type) {
                                yield nodes.stream().filter(type::matches).map(type::cast).toList();
                            }
                            yield List.copyOf(nodes);
                        }
                        default -> null;
                    });
        }

        LuckPerms api() {
            NodeBuilderRegistry registry = (NodeBuilderRegistry) Proxy.newProxyInstance(
                    NodeBuilderRegistry.class.getClassLoader(),
                    new Class<?>[]{NodeBuilderRegistry.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "forInheritance" -> {
                            AtomicReference<String> grp = new AtomicReference<>("streamsync_live");
                            yield Proxy.newProxyInstance(
                                    InheritanceNode.Builder.class.getClassLoader(),
                                    new Class<?>[]{InheritanceNode.Builder.class},
                                    (bp, bm, ba) -> switch (bm.getName()) {
                                        case "group" -> {
                                            grp.set((String) ba[0]);
                                            yield bp;
                                        }
                                        case "build" -> inheritanceNode(grp.get(), EMPTY_CONTEXT, false);
                                        default -> bp;
                                    });
                        }
                        case "forPrefix" -> {
                            AtomicReference<String> val = new AtomicReference<>("");
                            AtomicInteger prio = new AtomicInteger(1000);
                            yield Proxy.newProxyInstance(
                                    PrefixNode.Builder.class.getClassLoader(),
                                    new Class<?>[]{PrefixNode.Builder.class},
                                    (bp, bm, ba) -> switch (bm.getName()) {
                                        case "prefix" -> {
                                            val.set((String) ba[0]);
                                            yield bp;
                                        }
                                        case "priority" -> {
                                            prio.set((Integer) ba[0]);
                                            yield bp;
                                        }
                                        case "build" -> prefixNode(val.get(), prio.get(), EMPTY_CONTEXT);
                                        default -> bp;
                                    });
                        }
                        case "forSuffix" -> {
                            AtomicReference<String> val = new AtomicReference<>("");
                            AtomicInteger prio = new AtomicInteger(1000);
                            yield Proxy.newProxyInstance(
                                    SuffixNode.Builder.class.getClassLoader(),
                                    new Class<?>[]{SuffixNode.Builder.class},
                                    (bp, bm, ba) -> switch (bm.getName()) {
                                        case "suffix" -> {
                                            val.set((String) ba[0]);
                                            yield bp;
                                        }
                                        case "priority" -> {
                                            prio.set((Integer) ba[0]);
                                            yield bp;
                                        }
                                        case "build" -> suffixNode(val.get(), prio.get(), EMPTY_CONTEXT);
                                        default -> bp;
                                    });
                        }
                        default -> null;
                    });

            UserManager userManager = (UserManager) Proxy.newProxyInstance(
                    UserManager.class.getClassLoader(),
                    new Class<?>[]{UserManager.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "loadUser" -> {
                            loadCount.incrementAndGet();
                            UUID id = (UUID) args[0];
                            if (customLoader != null) {
                                yield customLoader.apply(id);
                            }
                            yield CompletableFuture.completedFuture(userProxy(id));
                        }
                        case "saveUser" -> {
                            saveCount.incrementAndGet();
                            yield CompletableFuture.completedFuture(null);
                        }
                        default -> null;
                    });

            Group existingGroup = (Group) Proxy.newProxyInstance(
                    Group.class.getClassLoader(),
                    new Class<?>[]{Group.class},
                    (proxy, method, args) -> "streamsync_live");

            GroupManager groupManager = (GroupManager) Proxy.newProxyInstance(
                    GroupManager.class.getClassLoader(),
                    new Class<?>[]{GroupManager.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "loadGroup" -> CompletableFuture.completedFuture(Optional.of(existingGroup));
                        default -> CompletableFuture.completedFuture(null);
                    });

            return (LuckPerms) Proxy.newProxyInstance(
                    LuckPerms.class.getClassLoader(),
                    new Class<?>[]{LuckPerms.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getUserManager" -> userManager;
                        case "getGroupManager" -> groupManager;
                        case "getNodeBuilderRegistry" -> registry;
                        default -> null;
                    });
        }
    }

    private static LuckPermsSettings settings(LuckPermsSettings.Mode mode) {
        return new LuckPermsSettings(
                true, mode, "streamsync_live", false,
                "", 1000, "", 1000,
                "&c&lLIVE &f", 1000, " &c[&fLIVE&c]", 1000);
    }

    @Test
    void applyFalseSkipsSaveWhenUserAlreadyLacksManagedNode() {
        FakeLuckPerms fake = new FakeLuckPerms();
        UUID uuid = UUID.randomUUID();
        LuckPermsTagHook hook = new LuckPermsTagHook(fake.api(), settings(LuckPermsSettings.Mode.GROUP), Logger.getLogger("LPTest"));

        hook.apply(uuid, false).join();

        assertEquals(1, fake.loadCount.get());
        assertEquals(0, fake.saveCount.get(), "Should not save user when no node was removed");
    }

    @Test
    void applyTrueSkipsSaveWhenManagedNodeAlreadyExists() {
        FakeLuckPerms fake = new FakeLuckPerms();
        UUID uuid = UUID.randomUUID();
        LuckPermsTagHook hook = new LuckPermsTagHook(fake.api(), settings(LuckPermsSettings.Mode.GROUP), Logger.getLogger("LPTest"));

        hook.apply(uuid, true).join();
        assertEquals(1, fake.saveCount.get());
        assertEquals(1, fake.userNodes.get(uuid).size());

        // Second apply(true) must be a no-op and skip saveUser
        hook.apply(uuid, true).join();
        assertEquals(1, fake.saveCount.get(), "Should not save user when node already existed");
        assertEquals(1, fake.userNodes.get(uuid).size());
    }

    @Test
    void applyFalsePreservesContextualAndExpiringNodesWhileClearingGlobalNode() {
        FakeLuckPerms fake = new FakeLuckPerms();
        UUID uuid = UUID.randomUUID();
        List<Node> nodes = fake.userNodes.computeIfAbsent(uuid, k -> new ArrayList<>());
        InheritanceNode global = inheritanceNode("streamsync_live", EMPTY_CONTEXT, false);
        InheritanceNode contextual = inheritanceNode("streamsync_live", SERVER_CONTEXT, false);
        InheritanceNode expiring = inheritanceNode("streamsync_live", EMPTY_CONTEXT, true);
        nodes.add(global);
        nodes.add(contextual);
        nodes.add(expiring);

        LuckPermsTagHook hook = new LuckPermsTagHook(fake.api(), settings(LuckPermsSettings.Mode.GROUP), Logger.getLogger("LPTest"));

        hook.apply(uuid, false).join();
        assertEquals(1, fake.saveCount.get());
        assertEquals(2, nodes.size());
        assertFalse(nodes.contains(global));
        assertTrue(nodes.contains(contextual));
        assertTrue(nodes.contains(expiring));

        // Calling apply(false) again must NOT clear contextual or expiring nodes and must skip save
        hook.apply(uuid, false).join();
        assertEquals(1, fake.saveCount.get());
        assertEquals(2, nodes.size());
    }

    @Test
    void metaPrefixAndMetaSuffixPreserveContextualNodesAndAreIdempotent() {
        FakeLuckPerms fake = new FakeLuckPerms();
        UUID prefixUser = UUID.randomUUID();
        fake.userNodes.computeIfAbsent(prefixUser, k -> new ArrayList<>())
                .add(prefixNode("&c&lLIVE &f", 1000, SERVER_CONTEXT));

        LuckPermsTagHook prefixHook = new LuckPermsTagHook(
                fake.api(), settings(LuckPermsSettings.Mode.META_PREFIX), Logger.getLogger("LPTest"));

        prefixHook.apply(prefixUser, true).join();
        assertEquals(2, fake.userNodes.get(prefixUser).size());
        assertEquals(1, fake.saveCount.get());

        prefixHook.apply(prefixUser, true).join();
        assertEquals(1, fake.saveCount.get());

        prefixHook.apply(prefixUser, false).join();
        assertEquals(1, fake.userNodes.get(prefixUser).size());
        assertEquals(2, fake.saveCount.get());

        prefixHook.apply(prefixUser, false).join();
        assertEquals(2, fake.saveCount.get());

        // Suffix mode
        UUID suffixUser = UUID.randomUUID();
        fake.userNodes.computeIfAbsent(suffixUser, k -> new ArrayList<>())
                .add(suffixNode(" &c[&fLIVE&c]", 1000, SERVER_CONTEXT));

        LuckPermsTagHook suffixHook = new LuckPermsTagHook(
                fake.api(), settings(LuckPermsSettings.Mode.META_SUFFIX), Logger.getLogger("LPTest"));

        suffixHook.apply(suffixUser, true).join();
        assertEquals(2, fake.userNodes.get(suffixUser).size());
        assertEquals(3, fake.saveCount.get());

        suffixHook.apply(suffixUser, false).join();
        assertEquals(1, fake.userNodes.get(suffixUser).size());
        assertEquals(4, fake.saveCount.get());
    }

    @Test
    void perUuidOperationsAreSerializedInOrder() {
        FakeLuckPerms fake = new FakeLuckPerms();
        UUID uuid = UUID.randomUUID();
        CompletableFuture<User> firstLoad = new CompletableFuture<>();
        AtomicInteger callIndex = new AtomicInteger();
        fake.customLoader = id -> callIndex.incrementAndGet() == 1
                ? firstLoad
                : CompletableFuture.completedFuture(fake.userProxy(id));

        LuckPermsTagHook hook = new LuckPermsTagHook(fake.api(), settings(LuckPermsSettings.Mode.GROUP), Logger.getLogger("LPTest"));

        CompletableFuture<Void> f1 = hook.apply(uuid, true);
        CompletableFuture<Void> f2 = hook.apply(uuid, false);

        // Second operation must wait for first operation to finish
        assertEquals(1, fake.loadCount.get());
        assertFalse(f2.isDone());

        firstLoad.complete(fake.userProxy(uuid));
        CompletableFuture.allOf(f1, f2).join();

        assertEquals(2, fake.loadCount.get());
        assertEquals(2, fake.saveCount.get());
        assertTrue(fake.userNodes.get(uuid).isEmpty());
    }
}
