package com.example.warvillagers;

import java.util.EnumSet;

import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.MeleeAttackGoal;
import net.minecraft.world.entity.ai.goal.target.NearestAttackableTargetGoal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.monster.Vex;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.AbstractArrow;
import net.minecraft.world.entity.projectile.Arrow;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.EntityAttributeModificationEvent;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;

@Mod("warvillagers")
public class WarVillagers {

    private static final String TEAM = "wv_team";   // 1 = ally, 2 = enemy
    private static final String ROLE = "wv_role";   // 1 = assault, 2 = drone operator
    private static final String HOME = "wv_home";   // int[3] base position
    private static final String FRONT = "wv_front"; // int[3] enemy base position

    private static final double ENEMY_CHANCE = 0.5;
    private static final double DRONE_OPERATOR_CHANCE = 0.4;

    // Real drone entity id from Super Warfare (vanilla Vex is used if it does not exist).
    private static final String DRONE_ID = "superbwarfare:drone";
    private static final String VEHICLE_NAMESPACE = "superbwarfare";

    public WarVillagers(IEventBus modBus) {
        modBus.addListener(this::addAttributes);
        NeoForge.EVENT_BUS.register(this);
    }

    private void addAttributes(EntityAttributeModificationEvent e) {
        e.add(EntityType.VILLAGER, Attributes.ATTACK_DAMAGE, 3.0);
    }

    // ---------- helpers ----------

    static int team(Entity e) { return e.getPersistentData().getInt(TEAM); }
    static int role(Entity e) { return e.getPersistentData().getInt(ROLE); }

    static int sideOf(LivingEntity e) {
        if (e instanceof Villager) return team(e);
        if (e instanceof Vex vx && vx.getOwner() instanceof Villager ov) return team(ov);
        return 0;
    }

    static boolean hostile(Villager v, LivingEntity o) {
        if (o == v) return false;
        int mine = team(v);
        int s = sideOf(o);
        if (mine == 2) {
            if (o instanceof Player p) return !p.isCreative() && !p.isSpectator();
            return s == 1;
        }
        return s == 2 || (s == 0 && o instanceof Monster);
    }

    static void updateName(Villager v) {
        String side = team(v) == 2 ? "§cВраг" : "§aСоюзник";
        String job = role(v) == 2 ? "Оператор дронов" : "Штурмовик";
        v.setCustomName(Component.literal(side + " · " + job));
        v.setCustomNameVisible(true);
    }

    static void launchDrone(Villager v, LivingEntity target) {
        EntityType<?> type = BuiltInRegistries.ENTITY_TYPE
                .getOptional(ResourceLocation.parse(DRONE_ID)).orElse(EntityType.VEX);
        Entity d = type.create(v.level());
        if (d == null) return;
        d.moveTo(v.getX(), v.getY() + 2, v.getZ());
        if (d instanceof Vex vex) {
            vex.setOwner(v);
            vex.setLimitedLife(300);
            vex.setTarget(target);
            vex.setCustomName(Component.literal("Дрон"));
        } else if (d instanceof Mob m) {
            m.setTarget(target);
        }
        v.level().addFreshEntity(d);
    }

    // ---------- bases ----------

    static void house(ServerLevel l, int x0, int z0, boolean enemy) {
        int y = l.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x0 + 2, z0 + 2);
        BlockState wall = enemy ? Blocks.RED_TERRACOTTA.defaultBlockState()
                                : Blocks.OAK_PLANKS.defaultBlockState();
        for (int dx = 0; dx < 5; dx++) {
            for (int dz = 0; dz < 5; dz++) {
                for (int dy = -1; dy <= 3; dy++) {
                    boolean edge = dx == 0 || dx == 4 || dz == 0 || dz == 4;
                    BlockState s;
                    if (dy == -1) s = Blocks.COBBLESTONE.defaultBlockState();
                    else if (dy == 3) s = wall;
                    else s = edge ? wall : Blocks.AIR.defaultBlockState();
                    if (dx == 2 && dz == 0 && (dy == 0 || dy == 1)) s = Blocks.AIR.defaultBlockState();
                    l.setBlock(new BlockPos(x0 + dx, y + dy, z0 + dz), s, 3);
                }
            }
        }
        l.setBlock(new BlockPos(x0 + 1, y, z0 + 1), Blocks.TORCH.defaultBlockState(), 3);
    }

    static void buildBase(ServerLevel l, BlockPos c, int team, BlockPos enemy) {
        int[] roles = {1, 1, 1, 1, 2, 2};
        for (int i = 0; i < 3; i++) house(l, c.getX() + i * 7 - 7, c.getZ(), team == 2);

        for (int k = 0; k < roles.length; k++) {
            int hx = c.getX() + (k % 3) * 7 - 7 + 2;
            int hz = c.getZ() + 2;
            int y = l.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, hx, hz);
            // spawn inside the house (floor is at y-1 of the house, so y is the roof-free height)
            Villager v = EntityType.VILLAGER.create(l);
            if (v == null) continue;
            BlockPos pos = new BlockPos(hx, y, hz);
            v.moveTo(hx + 0.5, y, hz + 0.5);
            v.finalizeSpawn(l, l.getCurrentDifficultyAt(pos), MobSpawnType.COMMAND, null);
            var data = v.getPersistentData();
            data.putInt(TEAM, team);
            data.putInt(ROLE, roles[k]);
            data.putIntArray(HOME, new int[]{c.getX(), c.getY(), c.getZ()});
            data.putIntArray(FRONT, new int[]{enemy.getX(), enemy.getY(), enemy.getZ()});
            l.addFreshEntity(v);
        }
    }

    static void startWar(ServerPlayer p) {
        ServerLevel l = p.serverLevel();
        Direction d = p.getDirection();
        BlockPos here = p.blockPosition();
        BlockPos ally = here.relative(d.getOpposite(), 8);
        BlockPos enemy = here.relative(d, 34);
        buildBase(l, ally, 1, enemy);
        buildBase(l, enemy, 2, ally);
        p.sendSystemMessage(Component.literal("Война началась: союзная база за спиной, вражеская впереди."));
    }

    // ---------- events ----------

    @SubscribeEvent
    public void onCommands(RegisterCommandsEvent e) {
        e.getDispatcher().register(Commands.literal("warvillagers")
                .requires(s -> s.hasPermission(2))
                .then(Commands.literal("war").executes(ctx -> {
                    startWar(ctx.getSource().getPlayerOrException());
                    return 1;
                })));
    }

    @SubscribeEvent
    public void onJoin(EntityJoinLevelEvent e) {
        if (e.getLevel().isClientSide() || !(e.getEntity() instanceof Villager v)) return;

        var data = v.getPersistentData();
        if (!data.contains(TEAM)) {
            data.putInt(TEAM, v.getRandom().nextDouble() < ENEMY_CHANCE ? 2 : 1);
        }
        if (!data.contains(ROLE)) {
            data.putInt(ROLE, v.getRandom().nextDouble() < DRONE_OPERATOR_CHANCE ? 2 : 1);
        }
        updateName(v);

        v.goalSelector.addGoal(1, new ShootGoal(v));
        v.goalSelector.addGoal(1, new DroneGoal(v));
        v.goalSelector.addGoal(2, new AssaultGoal(v));
        v.goalSelector.addGoal(2, new VehicleGoal(v));
        v.goalSelector.addGoal(2, new DismountGoal(v));
        v.goalSelector.addGoal(3, new MarchGoal(v));
        v.goalSelector.addGoal(4, new HomeGoal(v));
        v.targetSelector.addGoal(1, new NearestAttackableTargetGoal<>(
                v, LivingEntity.class, 10, true, false, o -> hostile(v, o)));
    }

    // Stick on a villager: click = switch side, sneak+click = switch role
    @SubscribeEvent
    public void onInteract(PlayerInteractEvent.EntityInteract e) {
        if (e.getHand() != InteractionHand.MAIN_HAND) return;
        if (!(e.getTarget() instanceof Villager v)) return;
        if (!e.getItemStack().is(Items.STICK)) return;

        e.setCanceled(true);
        e.setCancellationResult(InteractionResult.SUCCESS);
        if (e.getLevel().isClientSide()) return;

        var data = v.getPersistentData();
        if (e.getEntity().isShiftKeyDown()) data.putInt(ROLE, role(v) == 2 ? 1 : 2);
        else data.putInt(TEAM, team(v) == 2 ? 1 : 2);
        v.setTarget(null);
        updateName(v);
        e.getEntity().displayClientMessage(v.getCustomName(), true);
    }

    // ---------- goals ----------

    static class AssaultGoal extends MeleeAttackGoal {
        private final Villager v;
        AssaultGoal(Villager v) { super(v, 1.15, true); this.v = v; }
        @Override public boolean canUse() { return role(v) == 1 && super.canUse(); }
        @Override public boolean canContinueToUse() { return role(v) == 1 && super.canContinueToUse(); }
    }

    static class ShootGoal extends Goal {
        private final Villager v;
        private int cooldown;
        ShootGoal(Villager v) { this.v = v; setFlags(EnumSet.of(Flag.LOOK)); }

        @Override public boolean canUse() {
            LivingEntity t = v.getTarget();
            return role(v) == 1 && t != null && t.isAlive() && v.distanceToSqr(t) > 9.0;
        }

        @Override public void tick() {
            LivingEntity t = v.getTarget();
            if (t == null) return;
            v.getLookControl().setLookAt(t, 30f, 30f);
            if (--cooldown > 0 || !v.hasLineOfSight(t)) return;
            cooldown = 20;
            Arrow arrow = new Arrow(v.level(), v, new ItemStack(Items.ARROW), null);
            double dx = t.getX() - v.getX();
            double dy = t.getEyeY() - arrow.getY();
            double dz = t.getZ() - v.getZ();
            arrow.shoot(dx, dy, dz, 1.8f, 5f);
            arrow.pickup = AbstractArrow.Pickup.DISALLOWED;
            v.level().addFreshEntity(arrow);
        }
    }

    // Both sides: operators launch drones at whatever the enemy has (villagers, player)
    static class DroneGoal extends Goal {
        private final Villager v;
        private int cooldown = 20;
        DroneGoal(Villager v) { this.v = v; setFlags(EnumSet.of(Flag.LOOK)); }

        @Override public boolean canUse() {
            LivingEntity t = v.getTarget();
            return role(v) == 2 && t != null && t.isAlive();
        }

        @Override public void tick() {
            LivingEntity t = v.getTarget();
            if (t == null) return;
            v.getLookControl().setLookAt(t, 30f, 30f);
            if (--cooldown > 0) return;
            cooldown = 160;
            launchDrone(v, t);
        }
    }

    // Assault units try to board a nearby Super Warfare vehicle
    static class VehicleGoal extends Goal {
        private final Villager v;
        VehicleGoal(Villager v) { this.v = v; }

        @Override public boolean canUse() {
            LivingEntity t = v.getTarget();
            return role(v) == 1 && !v.isPassenger() && t != null
                    && v.tickCount % 40 == 0 && v.distanceToSqr(t) > 256;
        }

        @Override public boolean canContinueToUse() { return false; }

        @Override public void start() {
            AABB box = v.getBoundingBox().inflate(14);
            for (Entity e : v.level().getEntities(v, box)) {
                if (e instanceof Villager || e instanceof Player || e instanceof Projectile
                        || e instanceof ItemEntity || e instanceof Vex) continue;
                ResourceLocation id = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
                if (!id.getNamespace().equals(VEHICLE_NAMESPACE)) continue;
                boolean foreign = e.getPassengers().stream().anyMatch(
                        p -> p instanceof Player || (p instanceof Villager pv && team(pv) != team(v)));
                if (foreign) continue;
                if (v.startRiding(e)) return;
            }
        }
    }

    static class DismountGoal extends Goal {
        private final Villager v;
        DismountGoal(Villager v) { this.v = v; }
        @Override public boolean canUse() {
            return v.isPassenger() && v.getTarget() == null && v.tickCount % 100 == 0;
        }
        @Override public boolean canContinueToUse() { return false; }
        @Override public void start() { v.stopRiding(); }
    }

    // Periodic attack wave: assault units march to the enemy base
    static class MarchGoal extends Goal {
        private final Villager v;
        MarchGoal(Villager v) { this.v = v; setFlags(EnumSet.of(Flag.MOVE)); }

        private int[] front() { return v.getPersistentData().getIntArray(FRONT); }

        @Override public boolean canUse() {
            return role(v) == 1 && front().length == 3 && v.getTarget() == null
                    && !v.isPassenger() && v.level().getGameTime() % 3600 < 900;
        }
        @Override public boolean canContinueToUse() { return canUse() && !v.getNavigation().isDone(); }
        @Override public void start() {
            int[] f = front();
            v.getNavigation().moveTo(f[0], f[1], f[2], 1.0);
        }
    }

    // Otherwise stay near the base
    static class HomeGoal extends Goal {
        private final Villager v;
        HomeGoal(Villager v) { this.v = v; setFlags(EnumSet.of(Flag.MOVE)); }

        private int[] home() { return v.getPersistentData().getIntArray(HOME); }

        @Override public boolean canUse() {
            int[] h = home();
            return h.length == 3 && v.getTarget() == null && !v.isPassenger()
                    && v.distanceToSqr(h[0], h[1], h[2]) > 400;
        }
        @Override public boolean canContinueToUse() {
            return v.getTarget() == null && !v.getNavigation().isDone();
        }
        @Override public void start() {
            int[] h = home();
            v.getNavigation().moveTo(h[0], h[1], h[2], 0.9);
        }
    }
}
