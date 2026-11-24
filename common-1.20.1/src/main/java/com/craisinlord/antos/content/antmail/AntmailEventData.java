package com.craisinlord.antos.content.antmail;

import com.craisinlord.antos.AntOS;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.SimplePreparableReloadListener;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.advancements.Advancement;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.Map;
import java.util.Set;

public final class AntmailEventData extends SimplePreparableReloadListener<AntmailEventData.Loaded> {
    private static final AntmailEventData INSTANCE = new AntmailEventData();
    private static volatile Map<ResourceLocation, Definition> definitions = Map.of();
    private static volatile Map<ResourceLocation, Pool> pools = Map.of();
    private static volatile Set<ResourceLocation> junk = Set.of();
    private static volatile Map<String, String> junkSenderNames = Map.of();
    private static volatile TriggerIndex triggers = new TriggerIndex(Map.of(), Map.of(), Map.of());
    private static volatile Map<ResourceLocation, AntmailTakeover> takeovers = Map.of();
    private static final int RANDOM_MAIL_BATCH = 16;
    private static final int ADVANCEMENT_EVENT_BACKFILL_TICKS = 1200;
    private static volatile boolean advancementEvents;

    private AntmailEventData() {
    }

    public static AntmailEventData instance() {
        return INSTANCE;
    }

    public static Definition definition(String id) {
        ResourceLocation key = id == null || id.isBlank() ? null : ResourceLocation.tryParse(id);
        return key == null ? null : definitions.get(key);
    }

    public static boolean isJunk(ResourceLocation id) {
        return id != null && junk.contains(id);
    }

    public static boolean isJunkSender(String sender) {
        return junkSenderNames.containsKey(AntmailServerData.normalizeSender(sender));
    }

    public static String junkSenderName(String sender) {
        String normalized = AntmailServerData.normalizeSender(sender);
        String name = junkSenderNames.get(normalized);
        return name == null || name.isBlank() ? normalized : name;
    }

    private static boolean junkBlocked(AntmailServerData data, AntmailAddress address, ResourceLocation id, Definition definition) {
        return junk.contains(id) && data.junkBlocked(address, definition.sender());
    }

    public static AntmailTakeover takeover(ResourceLocation id) {
        return id == null ? null : takeovers.get(id);
    }

    public static List<ResourceLocation> takeoverIds() {
        return takeovers.keySet().stream().sorted(Comparator.comparing(ResourceLocation::toString)).toList();
    }

    public static List<ResourceLocation> definitionIds() {
        return definitions.keySet().stream().sorted(Comparator.comparing(ResourceLocation::toString)).toList();
    }

    public static int triggerEvent(ServerPlayer player, String type, String value) {
        if (player == null || type == null || value == null) return 0;
        AntmailServerData data = AntmailServerData.access(player.server);
        AntmailAddress address = data.deliveryAddressFor(player);
        if (address == null) return 0;
        List<ResourceLocation> matches = triggers.matching(type, value);
        fireMatching(player.server, data, address, type, value);
        return matches.size();
    }

    public static AntmailDeliveryResult.Status sendDefinition(ServerPlayer player, ResourceLocation id) {
        if (player == null || id == null) return AntmailDeliveryResult.Status.FAILED;
        Definition definition = definitions.get(id);
        if (definition == null) return AntmailDeliveryResult.Status.FAILED;
        AntmailServerData data = AntmailServerData.access(player.server);
        AntmailAddress address = data.deliveryAddressFor(player);
        if (address == null) return AntmailDeliveryResult.Status.ADDRESS_NOT_FOUND;
        if (definition.once() && data.isClaimed(address, id)) return AntmailDeliveryResult.Status.FAILED;
        AntmailDeliveryResult.Status status = deliver(player.server, data, address, id, definition, true);
        if (status == AntmailDeliveryResult.Status.DELIVERED || status == AntmailDeliveryResult.Status.QUEUED) {
            if (definition.once()) data.claimTrigger(address, id);
            if (definition.delivery() != null && !definition.delivery().onRead()
                    && data.claimPackage(address, id)) AntmailPackages.drop(player, definition.delivery());
        }
        return status;
    }

    public static void registerListeners() {
        com.craisinlord.antos.content.computer.ComputerTaskCompletionEvents.register(AntmailEventData::onTaskComplete);
        com.craisinlord.antos.content.antazon.AntazonUnlockMail.registerListener();
    }

    public static void onTick(MinecraftServer server) {
        long gameTime = server.overworld().getGameTime();
        long day = gameTime / 24000L;
        AntmailServerData data = AntmailServerData.access(server);
        data.rebaseSchedule(gameTime, server.overworld().getDayTime(), AntmailEventData::maxDelayFor);
        if (data.beginRandomMailDay(day)) data.queueRandomMail(data.profileAddresses(server));
        List<AntmailAddress> randomBatch = data.takeRandomMail(RANDOM_MAIL_BATCH);
        if (!randomBatch.isEmpty()) rollRandomMail(server, data, randomBatch);
        int tick = server.getTickCount();
        // every tick was way to much, once a sec is fine
        if (tick % 20 == 0) {
            Map<AntmailAddress, ServerPlayer> online = data.onlinePlayersByAddress(server);
            data.updateOnline(online.keySet());
            processSchedule(server, data, online);
        }
        if (tick % 40 == 0) {
            boolean backfill = !advancementEvents || tick % ADVANCEMENT_EVENT_BACKFILL_TICKS == 0;
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (backfill) backfillAdvancements(player);
                deliverPendingPackages(player);
            }
        }
    }

    public static void setAdvancementEvents(boolean available) {
        advancementEvents = available;
    }

    public static void onAdvancement(ServerPlayer player, Advancement advancement) {
        AntmailServerData data = AntmailServerData.access(player.server);
        AntmailAddress address = data.deliveryAddressFor(player);
        if (address == null) return;
        fireMatching(player.server, data, address, "advancement", advancement.getId().toString());
    }

    public static void onSession(ServerPlayer player, com.craisinlord.antos.content.computer.ComputerWorkspaceData.AccountInfo account) {
        AntmailServerData data = AntmailServerData.access(player.server);
        data.linkAccount(player.getUUID(), account.accountId());
        AntmailAddress address = AntmailAddress.ofUsername(account.username());
        data.purgeReadSelfDeleting(address);
        data.wakeOnline(address);
        backfillAdvancements(player);
        deliverPendingPackages(player);
    }

    public static void onMailRead(ServerPlayer player, AntmailAddress address, AntmailMessage message) {
        ResourceLocation readId = ResourceLocation.tryParse(message.definitionId());
        if (readId == null) return;
        AntmailServerData data = AntmailServerData.access(player.server);
        data.markDefinitionRead(address, readId);
        Definition read = definitions.get(readId);
        if (read != null && read.delivery() != null && read.delivery().onRead() && data.claimPackage(address, readId)) {
            AntmailPackages.drop(player, read.delivery());
        }
        fireMatching(player.server, data, address, "mail_read", readId.toString());
    }

    public static void onTaskComplete(ServerPlayer player, ResourceLocation taskId) {
        AntmailServerData data = AntmailServerData.access(player.server);
        AntmailAddress address = data.deliveryAddressFor(player);
        if (address == null) return;
        data.markTaskCompleted(address, taskId);
        fireMatching(player.server, data, address, "task_complete", taskId.toString());
    }

    public static void onDiskInstalled(ServerPlayer player, ResourceLocation diskId) {
        if (player == null || diskId == null) return;
        AntmailServerData data = AntmailServerData.access(player.server);
        AntmailAddress address = data.deliveryAddressFor(player);
        if (address != null) fireMatching(player.server, data, address, "disk_installed", diskId.toString());
    }

    public static void onGameRecord(ServerPlayer player, UUID profile, String mode, java.util.Set<String> improved) {
        AntmailServerData data = AntmailServerData.access(player.server);
        AntmailAddress address = data.deliveryAddressFor(player);
        if (address == null) return;
        for (ResourceLocation id : triggers.matching("game_record", mode)) {
            Definition definition = definitions.get(id);
            if (definition != null && (definition.once() || improved.contains(definition.trigger().metric())) && com.craisinlord.antos.content.computer.games.ComputerGameRecords.meets(
                    player.server, profile, mode, definition.trigger().metric(), definition.trigger().goal())) fire(player.server, data, address, id, definition);
        }
    }

    public static AntmailDeliveryResult.Status sendTest(ServerPlayer player, ResourceLocation id, JsonObject body) {
        AntmailServerData data = AntmailServerData.access(player.server);
        AntmailAddress address = data.deliveryAddressFor(player);
        if (address == null) return AntmailDeliveryResult.Status.ADDRESS_NOT_FOUND;
        Definition definition = parse(id, body);
        AntmailDeliveryResult.Status status = deliver(player.server, data, address, id, definition, true);
        if (definition.delivery() != null && (status == AntmailDeliveryResult.Status.DELIVERED || status == AntmailDeliveryResult.Status.QUEUED))
            AntmailPackages.drop(player, definition.delivery());
        return status;
    }

    private static void fireMatching(MinecraftServer server, AntmailServerData data, AntmailAddress address, String type, String value) {
        for (ResourceLocation definitionId : triggers.matching(type, value)) {
            fire(server, data, address, definitionId, definitions.get(definitionId));
        }
    }

    private record Earned(ResourceLocation id, Definition definition, java.time.Instant when) {
    }

    private static void backfillAdvancements(ServerPlayer player) {
        AntmailServerData data = AntmailServerData.access(player.server);
        AntmailAddress address = data.deliveryAddressFor(player);
        if (address == null) return;
        TriggerIndex index = triggers;
        if (index.advancements().isEmpty()) return;
        Set<ResourceLocation> remaining;
        synchronized (data) {
            if (data.advancementPendingKey != index) {
                data.advancementPending.clear();
                data.advancementPendingKey = index;
            }
            remaining = data.advancementPending.computeIfAbsent(address, ignored -> new java.util.LinkedHashSet<>(index.advancements().keySet()));
        }
        if (remaining.isEmpty()) return;
        List<Earned> earned = new ArrayList<>();
        for (java.util.Iterator<ResourceLocation> iterator = remaining.iterator(); iterator.hasNext(); ) {
            ResourceLocation definitionId = iterator.next();
            Definition definition = definitions.get(definitionId);
            if (definition == null || data.isClaimed(address, definitionId)) {
                iterator.remove();
                continue;
            }
            if (data.isScheduled(address, definitionId)) continue;
            Advancement holder = player.server.getAdvancements().getAdvancement(index.advancements().get(definitionId));
            if (holder == null) continue;
            var progress = player.getAdvancements().getOrStartProgress(holder);
            if (!progress.isDone()) continue;
            java.util.Date earnedAt = progress.getFirstProgressDate();
            java.time.Instant when = earnedAt == null ? null : earnedAt.toInstant();
            earned.add(new Earned(definitionId, definition, when == null ? java.time.Instant.EPOCH : when));
        }
        earned.sort(Comparator.comparing(Earned::when).thenComparing(entry -> entry.id().toString()));
        for (Earned entry : earned) fire(player.server, data, address, entry.id(), entry.definition());
    }

    private static void rollRandomMail(MinecraftServer server, AntmailServerData data, List<AntmailAddress> addresses) {
        var random = server.overworld().random;
        Map<ResourceLocation, List<ResourceLocation>> poolMembers = new HashMap<>();
        List<ResourceLocation> standalone = new ArrayList<>();
        for (ResourceLocation id : triggers.ofType("random")) {
            Definition definition = definitions.get(id);
            if (definition == null) continue;
            if (definition.trigger().pool() != null) poolMembers.computeIfAbsent(definition.trigger().pool(), ignored -> new ArrayList<>()).add(id);
            else standalone.add(id);
        }
        if (standalone.isEmpty() && poolMembers.isEmpty()) return;
        Pass pass = new Pass(server, data, null);
        for (AntmailAddress address : addresses) {
            if (data.inboxFull(address) && !data.canMakeRoom(address)) {
                AntmailNotifier.inboxFull(server, address);
                continue;
            }
            ServerPlayer player = pass.player(address);
            for (ResourceLocation id : standalone) {
                Definition definition = definitions.get(id);
                if (random.nextDouble() >= definition.trigger().chance()) continue;
                if (!junkBlocked(data, address, id, definition) && subscriptionEligible(pass, address, id, definition)
                        && conditionsPass(pass, address, player, definition)) fire(server, data, address, id, definition);
            }
            for (Map.Entry<ResourceLocation, List<ResourceLocation>> poolEntry : poolMembers.entrySet()) {
                Pool pool = pools.get(poolEntry.getKey());
                if (pool == null || random.nextDouble() >= pool.chancePerDay()) continue;
                List<ResourceLocation> eligible = new ArrayList<>();
                for (ResourceLocation id : poolEntry.getValue()) {
                    Definition definition = definitions.get(id);
                    if (definition.once() && data.isClaimed(address, id) || data.isScheduled(address, id)) continue;
                    if (junkBlocked(data, address, id, definition)) continue;
                    if (subscriptionEligible(pass, address, id, definition) && conditionsPass(pass, address, player, definition)) eligible.add(id);
                }
                if (eligible.isEmpty()) continue;
                Set<ResourceLocation> seen = data.poolSeen(address);
                List<ResourceLocation> unseen = new ArrayList<>(eligible.stream().filter(id -> !seen.contains(id)).toList());
                if (unseen.isEmpty()) {
                    data.resetPoolSeen(address, poolEntry.getValue());
                    unseen = new ArrayList<>(eligible);
                }
                for (int drawn = 0; drawn < pool.maxPerDay() && !unseen.isEmpty(); drawn++) {
                    ResourceLocation picked = weightedPick(unseen, random);
                    unseen.remove(picked);
                    data.markPoolSeen(address, picked);
                    fire(server, data, address, picked, definitions.get(picked));
                }
            }
        }
    }

    public static boolean subscriptionEligible(boolean definitionOnly, boolean poolOnly, ResourceLocation definition, ResourceLocation pool,
                                                java.util.Set<ResourceLocation> subscriptions) {
        return !definitionOnly && !poolOnly || subscriptions.contains(definition) || pool != null && subscriptions.contains(pool);
    }

    private static boolean subscriptionEligible(Pass pass, AntmailAddress address, ResourceLocation id, Definition definition) {
        if (!definition.trigger().type().equals("random")) return true;
        Pool pool = definition.trigger().pool() == null ? null : pools.get(definition.trigger().pool());
        boolean poolOnly = pool != null && pool.subscriptionOnly();
        if (!definition.trigger().subscriptionOnly() && !poolOnly) return true;
        return subscriptionEligible(definition.trigger().subscriptionOnly(), poolOnly, id, definition.trigger().pool(), pass.subscriptions(address));
    }

    private static ResourceLocation weightedPick(List<ResourceLocation> candidates, net.minecraft.util.RandomSource random) {
        int total = 0;
        for (ResourceLocation id : candidates) total += definitions.get(id).trigger().weight();
        int roll = random.nextInt(Math.max(1, total));
        for (ResourceLocation id : candidates) {
            roll -= definitions.get(id).trigger().weight();
            if (roll < 0) return id;
        }
        return candidates.get(candidates.size() - 1);
    }

    private static void fire(MinecraftServer server, AntmailServerData data, AntmailAddress address, ResourceLocation id, Definition definition) {
        if (definition == null || data.isScheduled(address, id) || definition.once() && data.isClaimed(address, id)) return;
        long delay = maxDelayTicks(definition);
        data.scheduleAtTime(address, id, server.overworld().getGameTime() + delay);
        if (delay <= 0L) processScheduled(server, data, address, id);
    }

    private static long maxDelayTicks(Definition definition) {
        if (definition == null) return 0L;
        return Math.max(0, definition.trigger().delay()) * 24000L + Math.max(0L, definition.trigger().delayTicks());
    }

    private static long maxDelayFor(ResourceLocation id) {
        return maxDelayTicks(definitions.get(id));
    }

    private static void processSchedule(MinecraftServer server, AntmailServerData data, Map<AntmailAddress, ServerPlayer> online) {
        long gameTime = server.overworld().getGameTime();
        List<AntmailServerData.ScheduledMail> due = data.dueSchedule(gameTime / 24000L);
        if (due.isEmpty()) return;
        long dayTime = server.overworld().getDayTime();
        Pass pass = new Pass(server, data, online);
        for (AntmailServerData.ScheduledMail entry : due) attempt(server, data, pass, entry, gameTime, dayTime);
    }

    private static void processScheduled(MinecraftServer server, AntmailServerData data, AntmailAddress address, ResourceLocation id) {
        List<AntmailServerData.ScheduledMail> entries = data.scheduledFor(address, id);
        if (entries.isEmpty()) return;
        long gameTime = server.overworld().getGameTime();
        long dayTime = server.overworld().getDayTime();
        Pass pass = new Pass(server, data, null);
        for (AntmailServerData.ScheduledMail entry : entries) attempt(server, data, pass, entry, gameTime, dayTime);
    }

    private static void attempt(MinecraftServer server, AntmailServerData data, Pass pass, AntmailServerData.ScheduledMail entry,
                                long gameTime, long dayTime) {
        if (!data.isScheduled(entry)) return;
        Definition definition = definitions.get(entry.definitionId());
        if (definition == null) {
            data.unschedule(entry);
            return;
        }
        if (gameTime < entry.dueTime()) return;
        if (junkBlocked(data, entry.address(), entry.definitionId(), definition)) {
            data.unschedule(entry);
            return;
        }
        ServerPlayer player = pass.player(entry.address());
        if (player == null && definition.conditions() != null && definition.conditions().needsPlayer()) {
            data.parkUntilOnline(entry);
            return;
        }
        if (definition.window() != null && !definition.window().contains(dayTime % 24000L)) return;
        if (!subscriptionEligible(pass, entry.address(), entry.definitionId(), definition) || !conditionsPass(pass, entry.address(), player, definition)) return;
        AntmailDeliveryResult.Status status = deliver(server, data, entry.address(), entry.definitionId(), definition, false);
        if (status == AntmailDeliveryResult.Status.MAILBOX_FULL) {
            data.parkUntilSpace(entry);
            return;
        }
        data.unschedule(entry);
        if (status != AntmailDeliveryResult.Status.DELIVERED && status != AntmailDeliveryResult.Status.QUEUED) return;
        if (definition.once()) data.claimTrigger(entry.address(), entry.definitionId());
        if (definition.delivery() != null && !definition.delivery().onRead()) {
            if (player == null) data.addPendingPackage(entry.address(), entry.definitionId());
            else if (data.claimPackage(entry.address(), entry.definitionId())) AntmailPackages.drop(player, definition.delivery());
        }
    }

    private static void deliverPendingPackages(ServerPlayer player) {
        AntmailServerData data = AntmailServerData.access(player.server);
        AntmailAddress address = data.deliveryAddressFor(player);
        if (address == null) return;
        for (ResourceLocation id : data.takePendingPackages(address)) {
            Definition definition = definitions.get(id);
            if (definition != null && definition.delivery() != null && data.claimPackage(address, id)) {
                AntmailPackages.drop(player, definition.delivery());
            }
        }
    }

    private static AntmailDeliveryResult.Status deliver(MinecraftServer server, AntmailServerData data, AntmailAddress recipient,
                                                        ResourceLocation id, Definition definition, boolean recordFullMailbox) {
        try {
            AntmailAddress sender = definition.sender().contains("@")
                    ? AntmailAddress.parse(definition.sender()) : AntmailAddress.ofUsername(definition.sender());
            java.util.UUID coinAccount = definition.antcoins() > 0 && com.craisinlord.antos.config.AntOSSettings.appEnabled("ANTAZON")
                    ? data.accountIdForAddress(server, recipient) : null;
            List<AntmailAttachment> attachments = coinAccount == null ? List.of() : List.of(new AntmailAttachment.Antcoins(definition.antcoins()));
            AntmailMessage message = AntmailMessage.create(sender, recipient, definition.subject(), definition.body(),
                    server.overworld().getGameTime(), attachments, id.toString());
            message.setPresentation(definition.style(), definition.senderDisplay(), definition.senderAvatarItem(),
                    definition.senderAvatarEntity(), definition.deleteAfterRead(), definition.notification());
            if (junk.contains(id)) message.markJunk();
            data.makeRoom(recipient);
            AntmailDeliveryResult.Status status = data.deliver(server, message, recordFullMailbox).status();
            if (status == AntmailDeliveryResult.Status.MAILBOX_FULL) AntmailNotifier.inboxFull(server, recipient);
            if (coinAccount != null && (status == AntmailDeliveryResult.Status.DELIVERED || status == AntmailDeliveryResult.Status.QUEUED)) {
                com.craisinlord.antos.content.antazon.AntazonServerData.access(server).credit(coinAccount, definition.antcoins());
            }
            if ((definition.wallpaper() != null || definition.takeover() != null)
                    && (status == AntmailDeliveryResult.Status.DELIVERED || status == AntmailDeliveryResult.Status.QUEUED)) {
                UUID profile = data.accountIdForAddress(server, recipient);
                if (profile != null) com.craisinlord.antos.content.computer.ComputerDesktopEffects.applyToAccount(server, profile, definition.wallpaper(), definition.takeover());
            }
            return status;
        } catch (IllegalArgumentException exception) {
            AntOS.LOGGER.warn("Antmail message {} could not be delivered: {}", id, exception.getMessage());
            return AntmailDeliveryResult.Status.FAILED;
        }
    }

    private static final class Pass {
        private final MinecraftServer server;
        private final AntmailServerData data;
        private Map<AntmailAddress, ServerPlayer> players;
        private final Map<AntmailAddress, Map<ResourceLocation, Boolean>> tasks = new HashMap<>();
        private final Map<AntmailAddress, Set<ResourceLocation>> subscriptions = new HashMap<>();

        private Pass(MinecraftServer server, AntmailServerData data, Map<AntmailAddress, ServerPlayer> players) {
            this.server = server;
            this.data = data;
            this.players = players;
        }

        ServerPlayer player(AntmailAddress address) {
            if (players == null) players = data.onlinePlayersByAddress(server);
            return players.get(address);
        }

        Set<ResourceLocation> subscriptions(AntmailAddress address) {
            return subscriptions.computeIfAbsent(address, ignored -> {
                UUID profile = data.accountIdForAddress(server, address);
                return profile == null ? Set.of()
                        : com.craisinlord.antos.content.computer.ComputerWorkspaceData.access(server).diskState(profile).subscriptions();
            });
        }

        boolean taskComplete(AntmailAddress address, ResourceLocation taskId) {
            if (data.hasCompletedTask(address, taskId)) return true;
            return tasks.computeIfAbsent(address, ignored -> new HashMap<>())
                    .computeIfAbsent(taskId, ignored -> AntmailEventData.taskComplete(server, address, taskId));
        }
    }

    private static boolean conditionsPass(Pass pass, AntmailAddress address, ServerPlayer player, Definition definition) {
        Conditions conditions = definition.conditions();
        if (conditions == null) return true;
        for (ResourceLocation id : conditions.mailRead()) if (!pass.data.hasReadDefinition(address, id)) return false;
        for (ResourceLocation id : conditions.tasksComplete()) if (!pass.taskComplete(address, id)) return false;
        if (!conditions.needsPlayer()) return true;
        if (player == null) return false;
        for (ResourceLocation id : conditions.advancements()) if (!hasAdvancement(player, id)) return false;
        for (ResourceLocation id : conditions.notAdvancements()) if (hasAdvancement(player, id)) return false;
        return conditions.dimension() == null || player.level().dimension().location().equals(conditions.dimension());
    }

    private static boolean hasAdvancement(ServerPlayer player, ResourceLocation id) {
        Advancement holder = player.server.getAdvancements().getAdvancement(id);
        return holder != null && player.getAdvancements().getOrStartProgress(holder).isDone();
    }

    private static boolean taskComplete(MinecraftServer server, AntmailAddress address, ResourceLocation taskId) {
        var workspaces = com.craisinlord.antos.content.computer.ComputerWorkspaceData.access(server);
        var account = workspaces.accountByUsername(address.username());
        if (account == null) return false;
        var progress = new com.craisinlord.antos.content.computer.ComputerTaskProgress();
        var saved = workspaces.workspaceSection(account.workspaceId(), "TaskProgress");
        if (saved != null) progress.load(saved);
        progress.mergeFrom(workspaces.progress(account.workspaceId()));
        return workspaces.effectiveProgress(account.accountId(), progress).isComplete(taskId);
    }

    @Override
    protected Loaded prepare(ResourceManager manager, ProfilerFiller profiler) {
        Map<ResourceLocation, Pool> loadedPools = new HashMap<>();
        Set<ResourceLocation> unblockablePools = new java.util.HashSet<>();
        Set<ResourceLocation> unblockableMessages = new java.util.HashSet<>();
        for (var resource : manager.listResources("antmail/pool", path -> path.getPath().endsWith(".json")).entrySet()) {
            ResourceLocation id = idFor(resource.getKey(), "antmail/pool/");
            try (var reader = resource.getValue().openAsReader()) {
                JsonObject object = JsonParser.parseReader(reader).getAsJsonObject();
                double chance = object.has("chance_per_day") ? object.get("chance_per_day").getAsDouble() : 1.0D;
                int max = object.has("max_per_day") ? object.get("max_per_day").getAsInt() : 1;
                loadedPools.put(id, new Pool(Math.max(0.0D, Math.min(1.0D, chance)), Math.max(0, max), object.has("subscription_only") && object.get("subscription_only").getAsBoolean()));
                if (object.has("blockable") && !object.get("blockable").getAsBoolean()) unblockablePools.add(id);
            } catch (Exception exception) {
                AntOS.LOGGER.warn("Ignoring malformed Antmail pool {}: {}", id, exception.getMessage());
            }
        }
        Map<ResourceLocation, Definition> loaded = new HashMap<>();
        for (var resource : manager.listResources("antmail/message", path -> path.getPath().endsWith(".json")).entrySet()) {
            ResourceLocation id = idFor(resource.getKey(), "antmail/message/");
            try (var reader = resource.getValue().openAsReader()) {
                JsonElement element = JsonParser.parseReader(reader);
                if (!element.isJsonObject()) continue;
                Definition definition = parse(id, element.getAsJsonObject());
                JsonObject raw = element.getAsJsonObject();
                if (raw.has("blockable") && !raw.get("blockable").getAsBoolean()) unblockableMessages.add(id);
                if (definition.trigger().pool() != null && !loadedPools.containsKey(definition.trigger().pool())) {
                    AntOS.LOGGER.warn("Antmail message {} uses missing pool {}; it will never be drawn", id, definition.trigger().pool());
                }
                loaded.put(id, definition);
            } catch (Exception exception) {
                AntOS.LOGGER.warn("Ignoring malformed Antmail message {}: {}", id, exception.getMessage());
            }
        }
        Set<ResourceLocation> loadedJunk = new java.util.HashSet<>();
        Map<String, String> senderNames = new java.util.TreeMap<>();
        for (Map.Entry<ResourceLocation, Definition> entry : loaded.entrySet()) {
            Definition definition = entry.getValue();
            if (!definition.trigger().type().equals("random") || unblockableMessages.contains(entry.getKey())
                    || definition.trigger().pool() != null && unblockablePools.contains(definition.trigger().pool())) continue;
            String sender = AntmailServerData.normalizeSender(definition.sender());
            if (sender.isEmpty()) continue;
            loadedJunk.add(entry.getKey());
            String name = definition.senderDisplay().isBlank() ? sender : definition.senderDisplay();
            senderNames.merge(sender, name, (first, second) -> first.equals(sender) ? second : first);
        }
        Map<ResourceLocation, AntmailTakeover> loadedTakeovers = new HashMap<>();
        for (var resource : manager.listResources("computer/takeover", path -> path.getPath().endsWith(".json")).entrySet()) {
            ResourceLocation id = idFor(resource.getKey(), "computer/takeover/");
            try (var reader = resource.getValue().openAsReader()) {
                JsonElement element = JsonParser.parseReader(reader);
                if (!element.isJsonObject()) continue;
                loadedTakeovers.put(id, AntmailTakeover.parse(id, element.getAsJsonObject()));
            } catch (Exception exception) {
                AntOS.LOGGER.warn("Ignoring malformed takeover {}: {}", id, exception.getMessage());
            }
        }
        for (Map.Entry<ResourceLocation, Definition> entry : loaded.entrySet()) {
            ResourceLocation takeover = entry.getValue().takeover();
            if (takeover != null && !loadedTakeovers.containsKey(takeover)) AntOS.LOGGER.warn("Antmail message {} uses missing takeover {}", entry.getKey(), takeover);
        }
        return new Loaded(Map.copyOf(loaded), Map.copyOf(loadedPools), Set.copyOf(loadedJunk), Map.copyOf(senderNames), Map.copyOf(loadedTakeovers));
    }

    private static ResourceLocation idFor(ResourceLocation file, String prefix) {
        String path = file.getPath();
        return new ResourceLocation(file.getNamespace(), path.substring(prefix.length(), path.length() - 5));
    }

    private static Definition parse(ResourceLocation id, JsonObject object) {
        JsonObject triggerObject = object.getAsJsonObject("trigger");
        String type = triggerObject.get("type").getAsString();
        String value = triggerObject.has("value") ? triggerObject.get("value").getAsString()
                : triggerObject.has("day") ? String.valueOf(triggerObject.get("day").getAsInt()) : "";
        ResourceLocation pool = null;
        if (triggerObject.has("pool")) {
            String raw = triggerObject.get("pool").getAsString();
            pool = raw.contains(":") ? ResourceLocation.tryParse(raw) : new ResourceLocation(id.getNamespace(), raw);
        }
        int weight = triggerObject.has("weight") ? Math.max(1, triggerObject.get("weight").getAsInt()) : 1;
        int delay = triggerObject.has("delay") ? Math.max(0, triggerObject.get("delay").getAsInt())
                : object.has("delay") ? Math.max(0, object.get("delay").getAsInt()) : 0;
        int delayMinutes = triggerObject.has("delay_minutes") ? Math.max(0, triggerObject.get("delay_minutes").getAsInt()) : 0;
        int delaySeconds = triggerObject.has("delay_seconds") ? Math.max(0, triggerObject.get("delay_seconds").getAsInt()) : 0;
        long delayTicks = (long) delayMinutes * 1200L + (long) delaySeconds * 20L;
        String metric = string(triggerObject, "metric");
        int goal = triggerObject.has("count") ? Math.max(1, triggerObject.get("count").getAsInt()) : 1;
        if (type.equals("game_record") && !com.craisinlord.antos.content.computer.games.ComputerGameRecords.METRICS.contains(metric))
            throw new IllegalArgumentException("Game mail needs a metric: wins, time, moves or score");
        Trigger trigger = new Trigger(type, value, pool, weight, delay, delayTicks, triggerObject.has("subscription_only") && triggerObject.get("subscription_only").getAsBoolean(),
                metric, goal);
        boolean once = object.has("once") ? object.get("once").getAsBoolean() : !type.equals("random");

        Conditions conditions = null;
        if (object.has("conditions") && object.get("conditions").isJsonObject()) {
            JsonObject row = object.getAsJsonObject("conditions");
            conditions = new Conditions(ids(row, "advancements"), ids(row, "not_advancements"), ids(row, "mail_read"),
                    ids(row, "tasks_complete"), row.has("dimension") ? ResourceLocation.tryParse(row.get("dimension").getAsString()) : null);
        }
        DeliverWindow window = null;
        if (object.has("deliver_window") && object.get("deliver_window").isJsonObject()) {
            JsonObject row = object.getAsJsonObject("deliver_window");
            window = new DeliverWindow(row.has("from") ? row.get("from").getAsInt() : 0, row.has("to") ? row.get("to").getAsInt() : 24000);
        }
        AntmailPackages.Delivery delivery = object.has("delivery") && object.get("delivery").isJsonObject()
                ? AntmailPackages.parse(object.getAsJsonObject("delivery")) : null;
        var wallpaper = com.craisinlord.antos.content.computer.ComputerDesktopEffects.WallpaperChange.parse("Antmail message " + id, object.get("wallpaper"));
        String takeoverText = string(object, "takeover");
        ResourceLocation takeover = takeoverText.isBlank() ? null : ResourceLocation.tryParse(takeoverText);
        if (!takeoverText.isBlank() && takeover == null) AntOS.LOGGER.warn("Antmail message {} has an invalid takeover ID {}", id, takeoverText);
        return new Definition(object.get("sender").getAsString(), object.get("subject").getAsString(), object.get("body").getAsString(),
                trigger, once, conditions, string(object, "style"), string(object, "sender_display"),
                string(object, "sender_avatar_item"), string(object, "sender_avatar_entity"),
                object.has("delete_after_read") && object.get("delete_after_read").getAsBoolean(), window,
                string(object, "notification"), delivery,
                object.has("antcoins") && object.get("antcoins").isJsonPrimitive() ? Math.max(0L, object.get("antcoins").getAsLong()) : 0L,
                wallpaper, takeover);
    }

    private static String string(JsonObject object, String key) {
        return object.has(key) && object.get(key).isJsonPrimitive() ? object.get(key).getAsString() : "";
    }

    private static List<ResourceLocation> ids(JsonObject object, String key) {
        if (!object.has(key)) return List.of();
        JsonElement element = object.get(key);
        List<ResourceLocation> result = new ArrayList<>();
        if (element.isJsonArray()) {
            for (JsonElement item : (JsonArray) element) result.add(ResourceLocation.tryParse(item.getAsString()));
        } else {
            result.add(ResourceLocation.tryParse(element.getAsString()));
        }
        return List.copyOf(result);
    }

    @Override
    protected void apply(Loaded loaded, ResourceManager manager, ProfilerFiller profiler) {
        definitions = loaded.messages();
        pools = loaded.pools();
        junk = loaded.junk();
        junkSenderNames = loaded.junkSenderNames();
        triggers = TriggerIndex.of(loaded.messages());
        takeovers = loaded.takeovers();
    }

    private record TriggerIndex(Map<String, List<ResourceLocation>> byType, Map<String, List<ResourceLocation>> byValue,
                                Map<ResourceLocation, ResourceLocation> advancements) {
        static TriggerIndex of(Map<ResourceLocation, Definition> definitions) {
            Map<String, List<ResourceLocation>> byType = new HashMap<>();
            Map<String, List<ResourceLocation>> byValue = new HashMap<>();
            List<ResourceLocation> ids = new ArrayList<>(definitions.keySet());
            ids.sort(Comparator.comparing(ResourceLocation::toString));
            for (ResourceLocation id : ids) {
                Trigger trigger = definitions.get(id).trigger();
                byType.computeIfAbsent(trigger.type(), ignored -> new ArrayList<>()).add(id);
                byValue.computeIfAbsent(key(trigger.type(), trigger.value()), ignored -> new ArrayList<>()).add(id);
            }
            byType.replaceAll((type, list) -> List.copyOf(list));
            byValue.replaceAll((type, list) -> List.copyOf(list));
            Map<ResourceLocation, ResourceLocation> advancements = new java.util.LinkedHashMap<>();
            for (ResourceLocation id : byType.getOrDefault("advancement", List.of())) {
                ResourceLocation advancementId = ResourceLocation.tryParse(definitions.get(id).trigger().value());
                if (advancementId != null) advancements.put(id, advancementId);
            }
            return new TriggerIndex(Map.copyOf(byType), Map.copyOf(byValue), java.util.Collections.unmodifiableMap(advancements));
        }

        List<ResourceLocation> ofType(String type) {
            return byType.getOrDefault(type, List.of());
        }

        List<ResourceLocation> matching(String type, String value) {
            return byValue.getOrDefault(key(type, value), List.of());
        }

        private static String key(String type, String value) {
            return type + "\0" + value;
        }
    }

    public record Loaded(Map<ResourceLocation, Definition> messages, Map<ResourceLocation, Pool> pools,
                         Set<ResourceLocation> junk, Map<String, String> junkSenderNames, Map<ResourceLocation, AntmailTakeover> takeovers) {
        public Loaded(Map<ResourceLocation, Definition> messages, Map<ResourceLocation, Pool> pools) {
            this(messages, pools, Set.of(), Map.of(), Map.of());
        }
        public Loaded(Map<ResourceLocation, Definition> messages, Map<ResourceLocation, Pool> pools,
                      Set<ResourceLocation> junk, Map<String, String> junkSenderNames) {
            this(messages, pools, junk, junkSenderNames, Map.of());
        }
    }

    public record Definition(String sender, String subject, String body, Trigger trigger, boolean once, Conditions conditions,
                             String style, String senderDisplay, String senderAvatarItem, String senderAvatarEntity,
                             boolean deleteAfterRead, DeliverWindow window,
                             String notification, AntmailPackages.Delivery delivery, long antcoins,
                             com.craisinlord.antos.content.computer.ComputerDesktopEffects.WallpaperChange wallpaper, ResourceLocation takeover) {
        public Definition(String sender, String subject, String body, Trigger trigger, boolean once, Conditions conditions,
                          String style, String senderDisplay, String senderAvatarItem, String senderAvatarEntity,
                          boolean deleteAfterRead, DeliverWindow window, String notification, AntmailPackages.Delivery delivery, long antcoins) {
            this(sender, subject, body, trigger, once, conditions, style, senderDisplay, senderAvatarItem, senderAvatarEntity,
                    deleteAfterRead, window, notification, delivery, antcoins, null, null);
        }
        public Definition(String sender, String subject, String body, Trigger trigger, boolean once, Conditions conditions,
                          String style, String senderDisplay, String senderAvatarItem, String senderAvatarEntity,
                          boolean deleteAfterRead, DeliverWindow window, String notification, AntmailPackages.Delivery delivery) {
            this(sender, subject, body, trigger, once, conditions, style, senderDisplay, senderAvatarItem, senderAvatarEntity,
                    deleteAfterRead, window, notification, delivery, 0L);
        }
    }

    public record Trigger(String type, String value, ResourceLocation pool, int weight, int delay, long delayTicks, boolean subscriptionOnly,
                          String metric, int goal) {
        public Trigger(String type, String value, ResourceLocation pool, int weight, int delay, long delayTicks, boolean subscriptionOnly) {
            this(type, value, pool, weight, delay, delayTicks, subscriptionOnly, "", 1);
        }
        public Trigger(String type, String value, ResourceLocation pool, int weight, int delay, boolean subscriptionOnly) { this(type, value, pool, weight, delay, 0L, subscriptionOnly); }
        public Trigger(String type, String value, ResourceLocation pool, int weight, int delay) { this(type, value, pool, weight, delay, 0L, false); }
        double chance() {
            try {
                return Math.max(0.0D, Math.min(1.0D, Double.parseDouble(value)));
            } catch (NumberFormatException ignored) {
                return 0.0D;
            }
        }
    }

    public record Pool(double chancePerDay, int maxPerDay, boolean subscriptionOnly) {
        public Pool(double chancePerDay, int maxPerDay) { this(chancePerDay, maxPerDay, false); }
    }

    public record Conditions(List<ResourceLocation> advancements, List<ResourceLocation> notAdvancements,
                             List<ResourceLocation> mailRead, List<ResourceLocation> tasksComplete, ResourceLocation dimension) {
        boolean needsPlayer() {
            return !advancements.isEmpty() || !notAdvancements.isEmpty() || dimension != null;
        }
    }

    public record DeliverWindow(int from, int to) {
        boolean contains(long timeOfDay) {
            return from <= to ? timeOfDay >= from && timeOfDay <= to : timeOfDay >= from || timeOfDay <= to;
        }
    }


public static void validateAuthoring(ResourceLocation id, JsonObject object) {
        Definition definition = parse(id, object);
        if (definition.sender().contains("@")) AntmailAddress.parse(definition.sender());
        else AntmailAddress.ofUsername(definition.sender());
        if (definition.trigger().type().isBlank() || definition.trigger().type().length() > 128)
            throw new IllegalArgumentException("Antmail needs a trigger type");
        if (definition.trigger().type().equals("random") && definition.trigger().pool() == null) {
            double chance;
            try { chance = Double.parseDouble(definition.trigger().value()); }
            catch (NumberFormatException exception) { throw new IllegalArgumentException("Random mail without a pool needs a numeric chance in trigger.value"); }
            if (!Double.isFinite(chance) || chance < 0 || chance > 1) throw new IllegalArgumentException("Random mail chance must be between 0 and 1");
        }
        if (definition.subject().isBlank()) throw new IllegalArgumentException("Antmail subject is required");
        if (object.has("takeover") && !object.get("takeover").getAsString().isBlank() && definition.takeover() == null)
            throw new IllegalArgumentException("Invalid desktop takeover ID");
        if (object.has("wallpaper") && definition.wallpaper() == null)
            throw new IllegalArgumentException("Wallpaper delivery needs an ID and force or unlock, or restore");
    }

    public static void validateAuthoringTakeover(ResourceLocation id, JsonObject object) { AntmailTakeover.parse(id, object); }

    public static List<ResourceLocation> poolIds() { return pools.keySet().stream().sorted().toList(); }
}
