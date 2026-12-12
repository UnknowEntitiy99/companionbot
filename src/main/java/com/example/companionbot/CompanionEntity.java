package com.example.companionbot;

import com.mojang.authlib.GameProfile;
import com.mojang.logging.LogUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.*;
import net.minecraft.world.entity.ai.goal.FloatGoal;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraftforge.registries.ForgeRegistries;
import org.slf4j.Logger;
import top.theillusivec4.curios.api.CuriosApi;

import javax.annotation.Nullable;
import java.util.*;

public class CompanionEntity extends PathfinderMob {
    public enum Mode { FOLLOW, STAY, GOTO }

    private static final Logger LOG = LogUtils.getLogger();
    private final SimpleContainer bag = new SimpleContainer(27);
    private final ItemStack[] synced = new ItemStack[EquipmentSlot.values().length];
    private final Set<MobEffect> mirrored = new HashSet<>();
    @Nullable private UUID owner;
    @Nullable private BotPlayer proxy;
    private CompoundTag proxyData = new CompoundTag();
    private Mode mode = Mode.FOLLOW;
    private BlockPos goal = BlockPos.ZERO;
    private boolean fighting;
    private String activeItem = "", activeMod = "";
    private int attackWait, powerWait, nextPower = 1, lastError = -200;

    public CompanionEntity(EntityType<? extends CompanionEntity> type, Level level) {
        super(type, level);
        Arrays.fill(synced, ItemStack.EMPTY);
        setPersistenceRequired();
        for (EquipmentSlot slot : EquipmentSlot.values()) setDropChance(slot, 0);
    }

    @Override
    protected void registerGoals() {
        goalSelector.addGoal(0, new FloatGoal(this));
    }

    public boolean isOwner(Player p) {
        return p.getUUID().equals(owner);
    }

    @Nullable
    private ServerPlayer ownerPlayer() {
        return owner == null ? null : getServer().getPlayerList().getPlayer(owner);
    }

    private void say(String text) {
        ServerPlayer p = ownerPlayer();
        if (p != null) p.sendSystemMessage(Component.literal("[Bot] " + text));
    }

    private boolean mayTeach(Player p) {
        return !CompanionMod.TEACH_NEEDS_OP.get() || p.hasPermissions(2);
    }

    // ---------- sahte oyuncu ile esitleme ----------

    private BotPlayer proxy() {
        if (proxy == null || proxy.serverLevel() != level()) {
            if (proxy != null) proxy.saveWithoutId(proxyData = new CompoundTag());
            String name = "Bot_" + getUUID().toString().substring(0, 8);
            UUID id = UUID.nameUUIDFromBytes(("companionbot:" + getUUID()).getBytes());
            proxy = new BotPlayer((ServerLevel) level(), new GameProfile(id, name));
            if (!proxyData.isEmpty()) proxy.load(proxyData.copy());
            Arrays.fill(synced, ItemStack.EMPTY);
        }
        proxy.absMoveTo(getX(), getY(), getZ(), getYHeadRot(), getXRot());
        proxy.setOnGround(onGround());
        return proxy;
    }

    /** Uc yonlu esitleme: hangi taraf degistiyse digeri onu alir. */
    private void sync() {
        BotPlayer p = proxy();
        for (EquipmentSlot slot : EquipmentSlot.values()) {
            int i = slot.ordinal();
            ItemStack theirs = p.getItemBySlot(slot);
            ItemStack mine = getItemBySlot(slot);
            ItemStack result;
            if (!ItemStack.matches(theirs, synced[i])) result = theirs;
            else if (!ItemStack.matches(mine, synced[i])) result = mine;
            else continue;
            p.getAttributes().removeAttributeModifiers(synced[i].getAttributeModifiers(slot));
            p.getAttributes().addTransientAttributeModifiers(result.getAttributeModifiers(slot));
            synced[i] = result.copy();
            if (result != theirs) p.setItemSlot(slot, result.copy());
            if (result != mine) setItemSlot(slot, result.copy());
        }
        Set<MobEffect> now = new HashSet<>();
        for (MobEffectInstance e : p.getActiveEffects()) {
            addEffect(new MobEffectInstance(e));
            now.add(e.getEffect());
        }
        for (MobEffect old : mirrored) if (!now.contains(old)) removeEffect(old);
        mirrored.clear();
        mirrored.addAll(now);
    }

    /** Baska modlarin kodu sahte oyuncuda hata verirse sunucu cokmesin. */
    private boolean safely(String what, Runnable action) {
        try {
            sync();
            action.run();
            sync();
            return true;
        } catch (Exception e) {
            LOG.error("Companion bot: {} basarisiz", what, e);
            if (tickCount - lastError >= 200) {
                lastError = tickCount;
                say(what + " sirasinda mod hatasi: " + e.getClass().getSimpleName() + " (loga bak).");
            }
            return false;
        }
    }

    // ---------- esyalar ----------

    private static String idOf(ItemStack s) {
        return String.valueOf(ForgeRegistries.ITEMS.getKey(s.getItem()));
    }

    public void learn(Player by, ItemStack stack) {
        if (stack.isEmpty() || owner == null) return;
        if (!mayTeach(by)) { say("Ogretmek icin OP gerekli."); return; }
        BotMemory.get(getServer()).learn(owner, idOf(stack), stack);
        say("Ogrendim: " + idOf(stack));
    }

    private void stash(ItemStack old) {
        if (old.isEmpty()) return;
        ItemStack left = bag.addItem(old.copy());
        if (!left.isEmpty()) spawnAtLocation(left);
    }

    /** Sira: el, bot cantasi, sahte oyuncunun envanteri, hafizadan uretme. */
    public boolean equip(String id) {
        if (idOf(getMainHandItem()).equals(id) && !getMainHandItem().isEmpty()) return true;
        ItemStack found = take(bag, id);
        if (found.isEmpty()) found = take(proxy().getInventory(), id);
        if (found.isEmpty()) found = conjure(id);
        if (found.isEmpty()) { say("Bu esya elimde yok ve uretemiyorum: " + id); return false; }
        stash(getMainHandItem());
        setItemSlot(EquipmentSlot.MAINHAND, found);
        sync();
        return true;
    }

    private static ItemStack take(net.minecraft.world.Container c, String id) {
        for (int i = 0; i < c.getContainerSize(); i++) {
            ItemStack s = c.getItem(i);
            if (!s.isEmpty() && idOf(s).equals(id)) return c.removeItemNoUpdate(i);
        }
        return ItemStack.EMPTY;
    }

    private boolean allowed() {
        ServerPlayer p = ownerPlayer();
        return CompanionMod.CONJURE.get() && p != null && mayTeach(p);
    }

    /** Once hafizadaki NBT'li hali, yoksa oyun kaydindan yeni esya. */
    private ItemStack conjure(String id) {
        if (!allowed()) return ItemStack.EMPTY;
        ItemStack known = BotMemory.get(getServer()).recall(owner, id);
        if (!known.isEmpty()) return known;
        var key = net.minecraft.resources.ResourceLocation.tryParse(id);
        if (key == null || !ForgeRegistries.ITEMS.containsKey(key)) return ItemStack.EMPTY;
        return new ItemStack(ForgeRegistries.ITEMS.getValue(key));
    }

    private static final String[][] ALIASES = {
            {"kara kedi", "cat"}, {"kedi", "cat"}, {"ugur bocegi", "ladybug"}, {"ugurbocegi", "ladybug"},
            {"kelebek", "butterfly"}, {"tilki", "fox"}, {"ari", "bee"}, {"kaplumbaga", "turtle"},
            {"tavus kusu", "peacock"}, {"tavus", "peacock"}, {"orumcek", "spider"}};

    /** Tum modlarin esyalari arasinda isimle arar; kimlik veya "" doner. */
    public static String find(String query, boolean wearableOnly) {
        for (String[] a : ALIASES) if (query.equals(a[0])) query = a[1];
        String q = query.replace(' ', '_');
        String best = "";
        int bestScore = Integer.MIN_VALUE;
        for (var key : ForgeRegistries.ITEMS.getKeys()) {
            if (key.getNamespace().equals("minecraft")) continue;
            ItemStack s = new ItemStack(ForgeRegistries.ITEMS.getValue(key));
            boolean wearable = s.getTags().anyMatch(t -> t.location().getNamespace().equals("curios"));
            if (wearableOnly && !wearable) continue;
            String id = key.toString();
            String path = key.getPath();
            if (!q.isEmpty() && !id.equals(q) && !path.contains(q)) continue;
            boolean miracle = id.contains("miracul") || id.contains("miracle");
            if (q.isEmpty() && !miracle) continue;
            int score = (id.equals(q) || path.equals(q) ? 10000 : 0) + (miracle ? 1000 : 0)
                    + (q.isEmpty() && path.contains("cat") ? 500 : 0) - path.length();
            if (score > bestScore) {
                bestScore = score;
                best = id;
            }
        }
        return best;
    }

    private static double damage(ItemStack s) {
        return s.getAttributeModifiers(EquipmentSlot.MAINHAND)
                .get(net.minecraft.world.entity.ai.attributes.Attributes.ATTACK_DAMAGE).stream()
                .mapToDouble(m -> m.getAmount()).sum();
    }

    /** Eldeki, cantadaki ve donusumle gelen esyalardan en gucluyu secer. */
    private void pickWeapon() {
        String chosen = role("weapon");
        if (!chosen.isEmpty()) { equip(chosen); return; }
        String best = "";
        double top = damage(getMainHandItem());
        for (net.minecraft.world.Container c : List.of(bag, proxy().getInventory())) {
            for (int i = 0; i < c.getContainerSize(); i++) {
                ItemStack s = c.getItem(i);
                if (!s.isEmpty() && damage(s) > top) { top = damage(s); best = idOf(s); }
            }
        }
        if (best.isEmpty() && top <= 0 && !activeMod.isEmpty() && allowed()) {
            for (var key : ForgeRegistries.ITEMS.getKeys()) {
                if (!key.getNamespace().equals(activeMod)) continue;
                double d = damage(new ItemStack(ForgeRegistries.ITEMS.getValue(key)));
                if (d > top) { top = d; best = key.toString(); }
            }
        }
        if (!best.isEmpty()) equip(best);
    }

    private String role(String role) {
        return owner == null ? "" : BotMemory.get(getServer()).section(owner, "roles").getString(role);
    }

    private boolean inCurios(String id) {
        return CuriosApi.getCuriosInventory(proxy()).resolve()
                .map(h -> h.getCurios().values().stream().anyMatch(c -> {
                    for (int i = 0; i < c.getStacks().getSlots(); i++)
                        if (idOf(c.getStacks().getStackInSlot(i)).equals(id)) return true;
                    return false;
                })).orElse(false);
    }

    /** Uygun bos Curios yuvasi varsa takar. */
    private boolean wearCurio(ItemStack stack) {
        return CuriosApi.getCuriosInventory(proxy()).resolve().map(h -> {
            for (var c : h.getCurios().values()) {
                var stacks = c.getStacks();
                for (int i = 0; i < stacks.getSlots(); i++) {
                    if (stacks.getStackInSlot(i).isEmpty() && stacks.isItemValid(i, stack)) {
                        stacks.setStackInSlot(i, stack.copy());
                        return true;
                    }
                }
            }
            return false;
        }).orElse(false);
    }

    private void removeCurio(String id) {
        CuriosApi.getCuriosInventory(proxy()).ifPresent(h -> h.getCurios().values().forEach(c -> {
            var stacks = c.getStacks();
            for (int i = 0; i < stacks.getSlots(); i++) {
                if (idOf(stacks.getStackInSlot(i)).equals(id)) {
                    stash(stacks.getStackInSlot(i));
                    stacks.setStackInSlot(i, ItemStack.EMPTY);
                }
            }
        }));
    }

    // ---------- eylemler ----------

    public void useHeld() {
        safely("Kullanma", () -> {
            BotPlayer p = proxy();
            LivingEntity t = getTarget();
            ItemStack s = p.getMainHandItem();
            if (s.isEmpty()) { say("Elim bos."); return; }
            if (t != null && distanceTo(t) < 4
                    && p.interactOn(t, InteractionHand.MAIN_HAND).consumesAction()) return;
            p.gameMode.useItem(p, level(), s, InteractionHand.MAIN_HAND);
            if (p.isUsingItem()) {
                // Yay gibi sarjli esyalar: 20 tick cekilmis say.
                ItemStack used = p.getUseItem();
                used.releaseUsing(level(), p, Math.max(0, used.getUseDuration() - 20));
                p.stopUsingItem();
            }
        });
    }

    public boolean macro(String name) {
        if (owner == null) return false;
        var macros = BotMemory.get(getServer()).section(owner, "macros");
        String key = macros.contains(activeMod + "/" + name) ? activeMod + "/" + name : name;
        if (!macros.contains(key)) return false;
        var packets = macros.getList(key, net.minecraft.nbt.Tag.TAG_COMPOUND);
        return safely(name, () -> proxy().replay(packets));
    }

    public void transform(String query) {
        String id = query.isEmpty() ? (activeItem.isEmpty() ? role("transform") : activeItem) : find(query, true);
        if (id.isEmpty() && query.isEmpty()) id = find("", true);
        if (id.isEmpty()) {
            if (!query.isEmpty() || !macro("donus")) say("Uygun donusum esyasi bulamadim.");
            return;
        }
        if (!activeItem.isEmpty() && !activeItem.equals(id)) {
            detransform();
            removeCurio(activeItem);
        }
        activeItem = id;
        activeMod = id.substring(0, id.indexOf(':'));
        if (!inCurios(id)) {
            if (idOf(getMainHandItem()).equals(id)) {
                stash(getMainHandItem());
                setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
                sync();
            }
            ItemStack s = take(bag, id);
            if (s.isEmpty()) s = take(proxy().getInventory(), id);
            if (s.isEmpty()) s = conjure(id);
            if (s.isEmpty()) { say("Donusum esyasi yok veya iznin yok: " + id); return; }
            if (!wearCurio(s)) {
                stash(s);
                if (equip(id)) useHeld();
            }
            sync();
        }
        macro("donus");
    }

    public void detransform() {
        if (macro("geri")) return;
        String id = activeItem.isEmpty() ? role("transform") : activeItem;
        if (id.isEmpty()) say("Cikarilacak donusum esyasi yok.");
        else safely("Geri donus", () -> removeCurio(id));
    }

    public void power(int n) {
        if (!macro("guc" + n)) say("Guc " + n + " ogretilmemis: /bot ogret guc" + n);
    }

    public void fight(@Nullable LivingEntity target) {
        if (target == null) {
            target = level().getEntitiesOfClass(LivingEntity.class, getBoundingBox().inflate(24),
                            e -> e instanceof Enemy && e.isAlive() && hasLineOfSight(e)).stream()
                    .min(Comparator.comparingDouble(this::distanceToSqr)).orElse(null);
        }
        if (target == null || target == this || target == ownerPlayer()
                || target instanceof CompanionEntity c && Objects.equals(c.owner, owner)) {
            say("Saldiracak uygun hedef yok.");
            return;
        }
        setTarget(target);
        fighting = true;
        powerWait = 40;
        transform("");
        pickWeapon();
    }

    public void command(Mode newMode, BlockPos pos) {
        mode = newMode;
        goal = pos;
        fighting = false;
        setTarget(null);
        getNavigation().stop();
    }

    // ---------- yapay zeka ----------

    @Override
    protected void customServerAiStep() {
        if (owner == null) {
            Player near = level().getNearestPlayer(this, 16);
            if (near != null) owner = near.getUUID();
        }
        safely("Tick", () -> proxy().botTick());

        LivingEntity t = getTarget();
        if (fighting && (t == null || !t.isAlive() || distanceTo(t) > 48)) {
            fighting = false;
            setTarget(null);
        }
        if (fighting) {
            combat(getTarget());
        } else if (mode == Mode.GOTO) {
            if (tickCount % 10 == 0) getNavigation().moveTo(goal.getX(), goal.getY(), goal.getZ(), 1.1);
            if (goal.closerToCenterThan(position(), 2)) mode = Mode.STAY;
        } else if (mode == Mode.FOLLOW) {
            ServerPlayer p = ownerPlayer();
            if (p != null && p.level() == level()) {
                double d = distanceTo(p);
                if (d > 24) teleportTo(p.getX(), p.getY(), p.getZ());
                else if (d > 4 && tickCount % 10 == 0) getNavigation().moveTo(p, 1.1);
                else if (d < 3) getNavigation().stop();
            }
        }
    }

    private void combat(LivingEntity t) {
        if (tickCount % 40 == 0) pickWeapon();
        lookAt(t, 180, 180);
        setYHeadRot(getYRot());
        if (distanceTo(t) > 2.5F) getNavigation().moveTo(t, 1.2);
        else getNavigation().stop();

        if (--attackWait <= 0 && distanceTo(t) < 3.2F && hasLineOfSight(t)) {
            attackWait = 15;
            swing(InteractionHand.MAIN_HAND);
            safely("Saldiri", () -> proxy().attack(t));
            if (t instanceof Mob m) m.setTarget(this);
        }
        if (--powerWait <= 0) {
            powerWait = CompanionMod.POWER_INTERVAL.get();
            macro("guc" + nextPower);
            nextPower = nextPower == 1 ? 2 : 1;
        }
    }

    // ---------- etkilesim ve kayit ----------

    @Override
    protected InteractionResult mobInteract(Player player, InteractionHand hand) {
        if (hand != InteractionHand.MAIN_HAND) return InteractionResult.PASS;
        if (level().isClientSide) return InteractionResult.SUCCESS;
        if (owner == null) owner = player.getUUID();
        if (!isOwner(player)) return InteractionResult.PASS;
        ItemStack held = player.getItemInHand(hand);
        if (!held.isEmpty()) learn(player, held);
        else openBag(player);
        return InteractionResult.SUCCESS;
    }

    public void openBag(Player player) {
        player.openMenu(new SimpleMenuProvider(
                (id, inv, p) -> ChestMenu.threeRows(id, inv, bag), getDisplayName()));
    }

    @Override
    protected void dropCustomDeathLoot(DamageSource source, int looting, boolean recentlyHit) {
        bag.removeAllItems().forEach(this::spawnAtLocation);
    }

    @Override
    public void addAdditionalSaveData(CompoundTag tag) {
        super.addAdditionalSaveData(tag);
        if (owner != null) tag.putUUID("Owner", owner);
        tag.putString("Mode", mode.name());
        tag.putLong("Goal", goal.asLong());
        tag.put("Bag", bag.createTag());
        if (proxy != null) proxy.saveWithoutId(proxyData = new CompoundTag());
        tag.put("Proxy", proxyData);
        tag.putString("ActiveItem", activeItem);
        tag.putString("ActiveMod", activeMod);
    }

    @Override
    public void readAdditionalSaveData(CompoundTag tag) {
        super.readAdditionalSaveData(tag);
        if (tag.hasUUID("Owner")) owner = tag.getUUID("Owner");
        if (tag.contains("Mode")) mode = Mode.valueOf(tag.getString("Mode"));
        goal = BlockPos.of(tag.getLong("Goal"));
        bag.fromTag(tag.getList("Bag", net.minecraft.nbt.Tag.TAG_COMPOUND));
        proxyData = tag.getCompound("Proxy");
        activeItem = tag.getString("ActiveItem");
        activeMod = tag.getString("ActiveMod");
    }
}
