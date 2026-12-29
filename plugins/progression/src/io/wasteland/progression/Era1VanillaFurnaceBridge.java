package io.wasteland.progression;

import io.wasteland.progression.era1.Era1BalanceCandidate;
import io.wasteland.progression.era1.Era1C4VanillaFurnacePolicy;
import io.wasteland.progression.era1.Era1C4VanillaFurnacePolicy.*;
import io.wasteland.progression.era1.Era1C4WiringPolicy;
import io.wasteland.progression.era1.Era1Models.GoalMetadata;
import io.wasteland.progression.season.SeasonPluginGate;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.Furnace;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.inventory.FurnaceExtractEvent;
import org.bukkit.event.inventory.FurnaceSmeltEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.FurnaceInventory;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Root/QA-only bridge for the C4 vanilla public furnace candidate route.
 *
 * <p>Evidence path:</p>
 * <ol>
 *   <li>An authorized survival member opens the registered FURNACE, or an un-cancelled
 *       InventoryClickEvent / InventoryDragEvent (MONITOR) targets its inventory. The bridge only records a
 *       pending probe and schedules it for the NEXT tick.</li>
 *   <li>On the next tick the probe re-reads the real block/chunk/Furnace, the online player's identity,
 *       game mode, world and distance, then reads the real smelting/result/fuel slots and real
 *       {@code Furnace#getBurnTime()}. It arms only when input &gt;= 8, result is empty, and fuel is legal
 *       COAL/CHARCOAL &gt;= 1 <b>or</b> real active burn ticks &gt; 0. This supports the legal order where the
 *       single coal was already consumed while the furnace is still burning.</li>
 *   <li>Production is counted only from un-cancelled real {@link FurnaceSmeltEvent} at MONITOR and only
 *       actual extraction from un-cancelled real {@link FurnaceExtractEvent}: verified authorized survival
 *       player, registered output material and real amount. Each callback gets an independent monotonic
 *       token; duplicate tokens are ignored by the tracker and never counted twice. Eight witnessed batches
 *       and exactly eight actually extracted items (partial extractions are summed) are required before the
 *       existing C4 ledger seam is called. There is no arbitrary delayed/post-smelt output-slot guess check,
 *       so quick extraction immediately after a smelt is not refused.</li>
 *   <li>Any InventoryMoveItemEvent whose source or destination is a registered furnace, non-member or
 *       non-survival interaction, input/output pollution, break/place/explosion, chunk unload or quit
 *       invalidates temporary evidence. The bridge never cancels any vanilla event, never moves/duplicates
 *       items and never fabricates an operator; ledger attribution remains the registered team
 *       representative exactly like the already verified Electric Furnace route.</li>
 * </ol>
 */
final class Era1VanillaFurnaceBridge implements Listener, AutoCloseable {
    private static final int MAX_REGISTERED_FURNACES = 8;
    private static final int MAX_SEEN_EVENT_TOKENS = 4096;
    private static final double MAX_PROBE_DISTANCE_SQ = 8.0 * 8.0;

    private final JavaPlugin plugin;
    private final NativeEra1C1Service service;
    private final Era1C4VanillaFurnacePolicy.Tracker tracker = new Era1C4VanillaFurnacePolicy.Tracker();
    private final Map<String, RegisteredOrder> ordersByFurnaceKey = new HashMap<>();
    private final Set<String> seenEventTokens = new LinkedHashSet<>();
    private final Map<String, PendingProbe> pendingProbes = new HashMap<>();
    private final AtomicLong eventTokenSeq = new AtomicLong();
    private final String instanceToken = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private long probeSeq;
    private BukkitTask ticker;
    private volatile boolean closed;

    private record PendingProbe(UUID actor, long seq) {}

    Era1VanillaFurnaceBridge(JavaPlugin plugin, NativeEra1C1Service service) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("main thread required");
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.service = Objects.requireNonNull(service, "service");
        if (!service.isEra1BalanceCandidateEnabled() || !service.isC4NativeEnabled()) {
            throw new IllegalStateException("vanilla furnace candidate gate is closed");
        }
        parseRegistrations();
        // TTL expiry only. There is deliberately no delayed post-smelt output guess/check.
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        try {
            this.ticker = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 20L, 20L);
        } catch (RuntimeException | LinkageError ex) {
            HandlerList.unregisterAll(this);
            throw ex;
        }
    }

    int registeredFurnaceCount() { return ordersByFurnaceKey.size(); }

    private void parseRegistrations() {
        if(service.isProductionMode())return; // production templates bind only to a genuine onsite participant
        List<String> raw = plugin.getConfig().getStringList("qa-era1-c4-vanilla-furnaces");
        if (raw == null) raw = List.of();
        if (raw.size() > MAX_REGISTERED_FURNACES) {
            plugin.getLogger().warning("[P3-Era1-Native] vanilla furnace list exceeds " + MAX_REGISTERED_FURNACES + "; none registered");
            return;
        }
        for (String line : raw) {
            RegisteredOrder order = parseRegistration(line, service.c4Engine().orElse(null));
            if (order == null) {
                plugin.getLogger().warning("[P3-Era1-Native] vanilla furnace registration rejected (fail-closed)");
                continue;
            }
            RegisteredOrder old = ordersByFurnaceKey.putIfAbsent(order.furnaceKey(), order);
            if (old != null) {
                plugin.getLogger().warning("[P3-Era1-Native] duplicate vanilla furnace registration ignored: " + order.furnaceKey());
                continue;
            }
            plugin.getLogger().info("[P3-Era1-Native] vanilla public furnace registered: site=" + order.siteId()
                    + " at=" + order.furnaceKey() + " recipe=" + order.recipe().input() + "->" + order.recipe().output()
                    + " team=" + order.teamId());
        }
    }

    /**
     * Strict registration syntax (never player-supplied):
     * {@code siteId|world,x,y,z|teamId|representativeUuid|memberUuid,memberUuid...|INPUT_MATERIAL|OUTPUT_MATERIAL}
     * The siteId must start with {@code era1_c4_public_furnace_}; recipe must be one of the five bounded
     * 8-batch recipes; world must equal the frozen C4 world; all members must be QA whitelist identities.
     */
    private RegisteredOrder parseRegistration(String raw, io.wasteland.progression.era1.Era1C4Engine engine) {
        if (raw == null || raw.isBlank() || engine == null) return null;
        String[] p = raw.trim().split("\\|", -1);
        if (p.length != 7) return null;
        String siteId = p[0].trim();
        if (!siteId.startsWith(Era1C4VanillaFurnacePolicy.SITE_ID_PREFIX) || siteId.length() > 96
                || !siteId.matches("[A-Za-z0-9_.:-]+")) return null;
        String[] coord = p[1].trim().split(",", -1);
        if (coord.length != 4) return null;
        String world = coord[0].trim();
        if (!world.matches("[A-Za-z0-9_.:-]{1,64}") || !world.equals(engine.primaryC4World())) return null;
        int x, y, z;
        try {
            x = Integer.parseInt(coord[1].trim());
            y = Integer.parseInt(coord[2].trim());
            z = Integer.parseInt(coord[3].trim());
        } catch (NumberFormatException ex) {
            return null;
        }
        String teamId = p[2].trim();
        if (!teamId.matches("[A-Za-z0-9_.:-]{1,64}")) return null;
        UUID representative = Era1C4WiringPolicy.parseUuid(p[3]);
        Set<UUID> members = Era1C4WiringPolicy.parseUuidList(p[4]);
        if (representative == null || members == null || !members.contains(representative)) return null;
        if (members.size() > Era1C4VanillaFurnacePolicy.MAX_AUTHORIZED_MEMBERS) return null;
        for (UUID member : members) {
            if (!service.actorPolicy().allowsSharedContributionIdentity(member)) return null;
        }
        Recipe recipe = Era1C4VanillaFurnacePolicy.recipe(p[5], p[6]);
        if (recipe == null) return null;
        GoalMetadata goal = engine.c4GoalsById().get(io.wasteland.progression.era1.Era1C4Engine.GOAL_TEAM_FURNACE_ORDER);
        if (goal == null || goal.target() != 1 || !goal.mandatory() || goal.weightPct() != 5) return null;
        return new RegisteredOrder(Era1BalanceCandidate.VERSION, siteId, world, x, y, z, teamId,
                representative, members, recipe, true);
    }

    // ------------------------------------------------------------------ interaction -> next-tick real re-read

    /** Registers a concrete configured public/plain furnace to the actual participant, no UUID input. */
    boolean registerProductionPlayer(Player player) {
        if(!service.isProductionMode()||!Bukkit.isPrimaryThread()||!canStillCredit()||player==null
                || !service.actorPolicy().allowsPlayerAction(player.getUniqueId(),player.isOp())
                || player.isDead()||!player.isOnline()||player.getGameMode()!=GameMode.SURVIVAL)return false;
        List<String> templates=plugin.getConfig().getStringList("season-production-c4-vanilla-furnaces");
        if(templates.size()>MAX_REGISTERED_FURNACES)return false;
        for(String line:templates) {
            String[] p=line.split("\\|",-1);
            if(p.length!=5)continue;
            UUID id=player.getUniqueId();
            RegisteredOrder order=parseRegistration(p[0]+"|"+p[1]+"|"+p[2]+"|"+id+"|"+id+"|"+p[3]+"|"+p[4],service.c4Engine().orElse(null));
            if(order==null||!productionScopeValid(order,player))continue;
            Location loc=player.getLocation();
            if(loc.getWorld()==null||!order.world().equals(loc.getWorld().getName())
                    ||loc.distanceSquared(new Location(loc.getWorld(),order.furnaceX()+.5,order.furnaceY()+.5,order.furnaceZ()+.5))>MAX_PROBE_DISTANCE_SQ)continue;
            RegisteredOrder old=ordersByFurnaceKey.get(order.furnaceKey());
            if(old!=null&&!old.representative().equals(id)) {
                Player prev=Bukkit.getPlayer(old.representative());
                if(prev!=null&&prev.isOnline())continue;
            }
            if(old!=null)invalidateEvidence(old,"explicit new onsite order registration");
            ordersByFurnaceKey.put(order.furnaceKey(),order);return true;
        }
        return false;
    }
    private boolean productionScopeValid(RegisteredOrder order,Player player) {
        if(!service.isProductionMode())return true;
        if(order==null||player==null||!service.actorPolicy().allowsPlayerAction(player.getUniqueId(),player.isOp()))return false;
        try{
            var w=Bukkit.getWorld(order.world());
            if(w==null||!w.isChunkLoaded(order.furnaceX()>>4,order.furnaceZ()>>4))return false;
            var loc=new Location(w,order.furnaceX(),order.furnaceY(),order.furnaceZ());
            if(loc.getBlock().getType()!=Material.FURNACE)return false;
            var data=com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils.getBlock(loc);
            if(data!=null)return false; // never accept a disguised Slimefun block
            return ProductionFacilityTeam.isAuthorizedLocation(plugin,loc,player.getUniqueId());
        }catch(RuntimeException|LinkageError ex){return false;}
    }
    private void handleInteraction(RegisteredOrder order, Player player, String trigger) {
        if (order == null || player == null) return;
        if (!order.authorized(player.getUniqueId()) || player.getGameMode() != GameMode.SURVIVAL || !productionScopeValid(order,player)) {
            // A non-member (or a non-survival actor) touching a registered furnace poisons any active chain.
            invalidateEvidence(order, "non-member/non-survival operation:" + trigger);
            return;
        }
        if (!canStillCredit()) {
            invalidateEvidence(order, "ledger/goal no longer open:" + trigger);
            return;
        }
        scheduleProbe(order, player, trigger);
    }

    private void scheduleProbe(RegisteredOrder order, Player player, String trigger) {
        if (closed) return;
        String key = order.furnaceKey();
        long seq = ++probeSeq;
        PendingProbe probe = new PendingProbe(player.getUniqueId(), seq);
        pendingProbes.put(key, probe);
        try {
            // Explicitly one tick later: the real Furnace/player state is re-read only in runProbe().
            Bukkit.getScheduler().runTaskLater(plugin, () -> runProbe(key, probe, trigger), 1L);
        } catch (RuntimeException ex) {
            pendingProbes.remove(key, probe);
            plugin.getLogger().warning("[P3-Era1-Native] vanilla furnace next-tick probe could not be scheduled: "
                    + ex.getClass().getSimpleName());
        }
    }

    private void runProbe(String key, PendingProbe expected, String trigger) {
        if (closed) return;
        PendingProbe current = pendingProbes.get(key);
        if (current == null || !current.equals(expected)) return;
        pendingProbes.remove(key);
        try {
            RegisteredOrder order = ordersByFurnaceKey.get(key);
            if (order == null) return;
            if (!canStillCredit()) {
                invalidateEvidence(order, "ledger/goal no longer open at recheck");
                return;
            }
            Player actor = Bukkit.getPlayer(expected.actor());
            if (actor == null || !actor.isOnline() || actor.isDead()) return;
            if (!order.authorized(actor.getUniqueId()) || actor.getGameMode() != GameMode.SURVIVAL || !productionScopeValid(order,actor)) {
                invalidateEvidence(order, "non-member/non-survival actor at next-tick recheck:" + trigger);
                return;
            }
            Location loc = actor.getLocation();
            if (loc == null || loc.getWorld() == null || !order.world().equals(loc.getWorld().getName())) return;
            double dx = loc.getX() - (order.furnaceX() + 0.5);
            double dy = loc.getY() - (order.furnaceY() + 0.5);
            double dz = loc.getZ() - (order.furnaceZ() + 0.5);
            if (dx * dx + dy * dy + dz * dz > MAX_PROBE_DISTANCE_SQ) return;

            org.bukkit.World world = Bukkit.getWorld(order.world());
            if (world == null) return;
            if (!world.isChunkLoaded(order.furnaceX() >> 4, order.furnaceZ() >> 4)) return;
            Block block = world.getBlockAt(order.furnaceX(), order.furnaceY(), order.furnaceZ());
            if (block.getType() != Material.FURNACE) {
                invalidateEvidence(order, "registered coordinates no longer FURNACE at recheck");
                return;
            }
            if (!(block.getState() instanceof Furnace furnace)) return;
            FurnaceInventory inv = furnace.getInventory();
            if (inv == null) return;
            ItemStack input = inv.getSmelting();
            ItemStack output = inv.getResult();
            ItemStack fuel = inv.getFuel();
            int activeBurnTicks = furnace.getBurnTime();
            long now = System.currentTimeMillis();
            ArmRequest request = new ArmRequest(order, actor.getUniqueId(), world.getName(),
                    block.getX(), block.getY(), block.getZ(), block.getType().name(),
                    world.isChunkLoaded(block.getX() >> 4, block.getZ() >> 4),
                    slotMaterial(input), slotAmount(input),
                    slotMaterial(output), slotAmount(output),
                    slotMaterial(fuel), slotAmount(fuel),
                    now, activeBurnTicks, true);
            Decision decision = tracker.recheckOrArm(request);
            if (decision.accepted() && decision.code() == Code.ARMED) {
                plugin.getLogger().info("[P3-Era1-Native] C4 vanilla furnace order armed: site=" + order.siteId()
                        + " by=" + actor.getUniqueId() + " input=" + order.recipe().input()
                        + " x" + order.recipe().requiredInput() + " activeBurnTicks=" + activeBurnTicks
                        + " trigger=" + trigger);
                actor.sendMessage("§6【公共炉订单】§f 已在登记公共炉启动订单：真实熔炼并完成 8 批后由登记成员手动取出全部 8 个产出即可计入 C4 同一目标。");
            } else if (!decision.accepted()) {
                if (decision.code() == Code.FURNACE_POLLUTED || decision.code() == Code.EXPIRED
                        || decision.code() == Code.UNAUTHORIZED_ACTOR || decision.code() == Code.NOT_SURVIVAL_MEMBER) {
                    plugin.getLogger().warning("[P3-Era1-Native] C4 vanilla furnace recheck invalidated evidence: "
                            + decision.code() + " " + decision.detail());
                } else if (decision.code() == Code.INPUT_NOT_ENOUGH || decision.code() == Code.FUEL_NOT_PROVEN) {
                    plugin.getLogger().info("[P3-Era1-Native] C4 vanilla furnace arm refused: "
                            + decision.code() + " " + decision.detail());
                    actor.sendMessage("§e【公共炉订单】未启动：" + decision.detail());
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("[P3-Era1-Native] vanilla furnace next-tick recheck failed closed: "
                    + ex.getClass().getSimpleName());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        if (closed || event == null || event.getAction() != Action.RIGHT_CLICK_BLOCK
                || event.getClickedBlock() == null || event.getHand() == null) return;
        try {
            if (event.getHand() != EquipmentSlot.HAND) return;
            Block block = event.getClickedBlock();
            if (block.getWorld() == null || event.getPlayer() == null) return;
            RegisteredOrder order = ordersByFurnaceKey.get(
                    furnaceKey(block.getWorld().getName(), block.getX(), block.getY(), block.getZ()));
            if (order == null) return;
            handleInteraction(order, event.getPlayer(), "interact");
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("[P3-Era1-Native] vanilla furnace interact check failed closed: "
                    + ex.getClass().getSimpleName());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryOpen(InventoryOpenEvent event) {
        if (closed || event == null || event.getView() == null) return;
        try {
            HumanEntity human = event.getPlayer();
            if (!(human instanceof Player player)) return;
            RegisteredOrder order = registeredOrderForInventory(event.getView().getTopInventory());
            if (order == null) return;
            handleInteraction(order, player, "open");
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("[P3-Era1-Native] vanilla furnace open check failed closed: "
                    + ex.getClass().getSimpleName());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        if (closed || event == null || event.getView() == null) return;
        try {
            HumanEntity who = event.getWhoClicked();
            if (!(who instanceof Player player)) return;
            RegisteredOrder order = registeredOrderForInventory(event.getView().getTopInventory());
            if (order == null) order = registeredOrderForInventory(event.getClickedInventory());
            if (order == null) return;
            handleInteraction(order, player, "inventory-click");
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("[P3-Era1-Native] vanilla furnace click check failed closed: "
                    + ex.getClass().getSimpleName());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (closed || event == null || event.getView() == null) return;
        try {
            HumanEntity who = event.getWhoClicked();
            if (!(who instanceof Player player)) return;
            RegisteredOrder order = registeredOrderForInventory(event.getView().getTopInventory());
            if (order == null) return;
            handleInteraction(order, player, "inventory-drag");
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("[P3-Era1-Native] vanilla furnace drag check failed closed: "
                    + ex.getClass().getSimpleName());
        }
    }

    /**
     * Any hopper/automated InventoryMoveItemEvent whose source OR destination is a registered furnace makes
     * the temporary evidence untrusted. The event is never cancelled and vanilla hopper behaviour is kept.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryMoveItem(InventoryMoveItemEvent event) {
        if (closed || event == null) return;
        try {
            invalidateIfRegisteredInventory(event.getSource(), "inventory-move-source");
            invalidateIfRegisteredInventory(event.getDestination(), "inventory-move-destination");
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("[P3-Era1-Native] vanilla furnace hopper invalidation failed closed: "
                    + ex.getClass().getSimpleName());
        }
    }

    private void invalidateIfRegisteredInventory(Inventory inventory, String reason) {
        RegisteredOrder order = registeredOrderForInventory(inventory);
        if (order != null) invalidateEvidence(order, reason);
    }

    private RegisteredOrder registeredOrderForInventory(Inventory inventory) {
        if (!(inventory instanceof FurnaceInventory)) return null;
        Location loc = inventory.getLocation();
        if (loc == null || loc.getWorld() == null) return null;
        return ordersByFurnaceKey.get(furnaceKey(loc.getWorld().getName(),
                loc.getBlockX(), loc.getBlockY(), loc.getBlockZ()));
    }

    // ------------------------------------------------------------------ real smelt / extract evidence

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSmelt(FurnaceSmeltEvent event) {
        if (closed || event == null || event.getBlock() == null || event.getBlock().getWorld() == null) return;
        try {
            Block block = event.getBlock();
            String world = block.getWorld().getName();
            String key = furnaceKey(world, block.getX(), block.getY(), block.getZ());
            RegisteredOrder order = ordersByFurnaceKey.get(key);
            if (order == null) return;
            if (!canStillCredit()) {
                invalidateEvidence(order, "ledger/goal no longer open at smelt");
                return;
            }
            if (!block.getWorld().isChunkLoaded(block.getX() >> 4, block.getZ() >> 4)
                    || block.getType() != Material.FURNACE) {
                invalidateEvidence(order, "registered furnace block/chunk untrusted at smelt");
                return;
            }
            long now = System.currentTimeMillis();
            String token = nextEventToken("smelt");
            if (!rememberEventToken(token)) return;
            ItemStack source = event.getSource();
            ItemStack result = event.getResult();
            SmeltObservation obs = new SmeltObservation(token, world, block.getX(), block.getY(), block.getZ(),
                    slotMaterial(source), slotAmount(source), slotMaterial(result), slotAmount(result), now);
            Decision decision = tracker.observeSmelt(obs);
            if (!decision.accepted() && decision.code() != Code.INVALIDATION) {
                plugin.getLogger().info("[P3-Era1-Native] C4 vanilla furnace smelt evidence refused: "
                        + decision.code() + " " + decision.detail());
            }
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("[P3-Era1-Native] vanilla furnace smelt evidence failed closed: "
                    + ex.getClass().getSimpleName());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onExtract(FurnaceExtractEvent event) {
        if (closed || event == null) return;
        try {
            Block block = event.getBlock();
            Player player = event.getPlayer();
            if (block == null || block.getWorld() == null || player == null) return;
            String world = block.getWorld().getName();
            String key = furnaceKey(world, block.getX(), block.getY(), block.getZ());
            RegisteredOrder order = ordersByFurnaceKey.get(key);
            if (order == null) return;
            if (!order.authorized(player.getUniqueId()) || player.getGameMode() != GameMode.SURVIVAL || !productionScopeValid(order,player)) {
                // An outsider / non-survival actor emptying our registered furnace destroys the evidence chain.
                invalidateEvidence(order, "non-member/non-survival extract");
                return;
            }
            if (!canStillCredit()) {
                invalidateEvidence(order, "ledger/goal no longer open at extract");
                return;
            }
            if (!block.getWorld().isChunkLoaded(block.getX() >> 4, block.getZ() >> 4)
                    || block.getType() != Material.FURNACE) {
                invalidateEvidence(order, "registered furnace block/chunk untrusted at extract");
                return;
            }
            long now = System.currentTimeMillis();
            String token = nextEventToken("extract");
            if (!rememberEventToken(token)) return;
            ExtractObservation obs = new ExtractObservation(token, player.getUniqueId(), world,
                    block.getX(), block.getY(), block.getZ(),
                    event.getItemType() == null ? "" : event.getItemType().name(), event.getItemAmount(), now);
            Decision decision = tracker.observeExtract(obs);
            if (!decision.accepted()) {
                if (decision.code() != Code.INVALIDATION) {
                    plugin.getLogger().info("[P3-Era1-Native] C4 vanilla furnace extract evidence refused: "
                            + decision.code() + " " + decision.detail());
                }
                return;
            }
            if (decision.verified().isPresent()) {
                VerifiedOrder verified = decision.verified().get();
                var result = service.handleNativeC4VanillaFurnaceOrder(verified);
                if (result == null || !result.credited()) {
                    plugin.getLogger().info("[P3-Era1-Native] C4 vanilla furnace order not credited: "
                            + (result == null ? "null" : result.code()));
                    player.sendMessage("§e【公共炉订单】真实产出证据已完整，但本次未计入："
                            + (result == null ? "未知原因" : result.message()));
                }
            } else {
                plugin.getLogger().info("[P3-Era1-Native] C4 vanilla furnace progress: batches="
                        + decision.observedBatches() + "/8 produced=" + decision.observedOutput()
                        + "/" + order.recipe().expectedOutput());
            }
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("[P3-Era1-Native] vanilla furnace extract evidence failed closed: "
                    + ex.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------------ invalidation / expiry / bounded lifecycle

    private void tick() {
        if (closed) return;
        try {
            long now = System.currentTimeMillis();
            int expired = tracker.expire(now);
            if (expired > 0) {
                plugin.getLogger().info("[P3-Era1-Native] vanilla furnace temporary evidence expired: " + expired);
            }
            while (seenEventTokens.size() > MAX_SEEN_EVENT_TOKENS) {
                Iterator<String> i = seenEventTokens.iterator();
                if (!i.hasNext()) break;
                i.next();
                i.remove();
            }
        } catch (RuntimeException | LinkageError ex) {
            closed = true;
            plugin.getLogger().warning("[P3-Era1-Native] vanilla furnace ticker isolated; route closed: "
                    + ex.getClass().getSimpleName());
        }
    }

    private boolean canStillCredit() {
        if (closed || !service.isEra1BalanceCandidateEnabled() || !service.isC4NativeEnabled()) return false;
        var engine = service.c4Engine().orElse(null);
        if (engine == null) return false;
        var ledger = engine.ledger();
        if (!ledger.isChapterOpen(4) || !ledger.isGoalOpen(4, io.wasteland.progression.era1.Era1C4Engine.GOAL_TEAM_FURNACE_ORDER)) return false;
        return !ledger.isPaused() && ledger.eraTransitionState() == io.wasteland.progression.season.SeasonModels.EraTransitionState.NONE;
    }

    private String nextEventToken(String kind) {
        // Independent token per real callback; also namespaced by a per-bridge random instance id so ledger
        // receipts cannot collide with a different process or another callback type.
        return kind + "-" + instanceToken + "-" + eventTokenSeq.incrementAndGet();
    }

    private boolean rememberEventToken(String token) {
        return seenEventTokens.add(token);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        if (closed || event == null || event.getBlock() == null || event.getBlock().getWorld() == null) return;
        invalidateBlock(event.getBlock(), "break");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        if (closed || event == null || event.getBlock() == null || event.getBlock().getWorld() == null) return;
        invalidateBlock(event.getBlock(), "place");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onExplode(BlockExplodeEvent event) {
        if (closed || event == null) return;
        try {
            for (Block b : event.blockList()) invalidateBlock(b, "block-explode");
        } catch (RuntimeException ignored) {}
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        if (closed || event == null) return;
        try {
            for (Block b : event.blockList()) invalidateBlock(b, "entity-explode");
        } catch (RuntimeException ignored) {}
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChunkUnload(ChunkUnloadEvent event) {
        if (closed || event == null || event.getChunk() == null) return;
        try {
            String world = event.getChunk().getWorld().getName();
            int chunkX = event.getChunk().getX();
            int chunkZ = event.getChunk().getZ();
            for (RegisteredOrder order : ordersByFurnaceKey.values()) {
                if (order.world().equals(world)
                        && (order.furnaceX() >> 4) == chunkX
                        && (order.furnaceZ() >> 4) == chunkZ) {
                    pendingProbes.remove(order.furnaceKey());
                    boolean had = tracker.hasEvidenceAt(order.world(), order.furnaceX(), order.furnaceY(), order.furnaceZ());
                    tracker.invalidateChunk(world, chunkX, chunkZ);
                    if (had) plugin.getLogger().info("[P3-Era1-Native] C4 vanilla furnace evidence invalidated: site="
                            + order.siteId() + " reason=chunk-unload");
                }
            }
            tracker.invalidateChunk(world, chunkX, chunkZ);
        } catch (RuntimeException ignored) {}
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        if (closed || event == null || event.getPlayer() == null) return;
        try {
            UUID player = event.getPlayer().getUniqueId();
            pendingProbes.entrySet().removeIf(e -> e.getValue().actor().equals(player));
            tracker.invalidatePlayer(player);
        } catch (RuntimeException ignored) {}
    }

    private void invalidateBlock(Block block, String reason) {
        try {
            if (block == null || block.getWorld() == null) return;
            String world = block.getWorld().getName();
            int x = block.getX(), y = block.getY(), z = block.getZ();
            String key = furnaceKey(world, x, y, z);
            RegisteredOrder order = ordersByFurnaceKey.get(key);
            if (order == null && !tracker.hasEvidenceAt(world, x, y, z)) return;
            pendingProbes.remove(key);
            boolean had = tracker.hasEvidenceAt(world, x, y, z);
            tracker.invalidateFurnace(world, x, y, z);
            if (had && order != null) plugin.getLogger().info("[P3-Era1-Native] C4 vanilla furnace evidence invalidated: site="
                    + order.siteId() + " reason=" + reason);
        } catch (RuntimeException ignored) {}
    }

    private void invalidateEvidence(RegisteredOrder order, String reason) {
        if (order == null) return;
        pendingProbes.remove(order.furnaceKey());
        boolean had = tracker.hasEvidenceAt(order.world(), order.furnaceX(), order.furnaceY(), order.furnaceZ());
        tracker.invalidateFurnace(order.world(), order.furnaceX(), order.furnaceY(), order.furnaceZ());
        if (had) plugin.getLogger().info("[P3-Era1-Native] C4 vanilla furnace evidence invalidated: site="
                + order.siteId() + " reason=" + reason);
    }

    private static String slotMaterial(ItemStack item) {
        if (item == null || item.getType().isAir() || item.getAmount() <= 0) return "";
        return item.getType().name();
    }

    private static int slotAmount(ItemStack item) {
        if (item == null || item.getType().isAir() || item.getAmount() <= 0) return 0;
        return item.getAmount();
    }

    private static String furnaceKey(String world, int x, int y, int z) {
        return world + ":" + x + ":" + y + ":" + z;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try { if (ticker != null) ticker.cancel(); } catch (RuntimeException ignored) {}
        ticker = null;
        try { HandlerList.unregisterAll(this); } catch (RuntimeException ignored) {}
        tracker.clear();
        pendingProbes.clear();
        seenEventTokens.clear();
    }
}
